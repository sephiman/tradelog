// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.coinbase

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.sephilabs.tradelog.common.errors.AppException
import com.sephilabs.tradelog.config.AppProperties
import com.sephilabs.tradelog.connector.*
import com.sephilabs.tradelog.datasource.SourceKind
import com.sephilabs.tradelog.position.PositionSide
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.Instant
import java.util.*

/**
 * Coinbase Advanced Trade v3 REST futures / perpetual-style products (EU / CFM). Closed positions
 * are reconstructed from historical fills; only USDC/USD-margined products are kept.
 */
@Component
class CoinbaseEuFuturesConnector(
    props: AppProperties,
    mapper: ObjectMapper,
) : ReconstructingConnector(props.connectors.coinbaseEu, mapper), BalanceConnector, OpenPositionConnector {

    override val kind = SourceKind.COINBASE_EU_FUTURES

    override val backfillDays = 365L
    override val windowDays = 7L
    override val pacingMs = 250L
    override val derivePnlFromPrices = true

    override fun normalizeSymbol(raw: String): Symbol {
        val s = raw.uppercase()
        return when {
            s.endsWith("-PERP-INTX") || s.endsWith("-PERP") -> {
                val base = s.substringBefore("-PERP")
                Symbol(base, "USDC")
            }
            s.startsWith("BIP-") || s.contains("-CDE") -> {
                // Dated / index futures settle in USD on CFM.
                val base = s.removePrefix("BIP-").substringBefore("-")
                Symbol(base, "USD")
            }
            else -> Symbols.split(s)
        }
    }

    override fun authorize(
        creds: ExchangeCredentials,
        method: String,
        path: String,
        query: SortedMap<String, String>,
    ): Auth {
        val jwt = CoinbaseJwt.build(
            uri = "$method api.coinbase.com$path?${query.entries.joinToString("&") { "${it.key}=${it.value}" }}",
            keyName = creds.apiKey.trim(),
            privateKey = creds.apiSecret.trim(),
        )
        return Auth(headers = mapOf("Authorization" to "Bearer $jwt"))
    }

    override fun checkEnvelope(root: JsonNode, path: String) {
        val error = root.path("error")
        if (error.isMissingNode || error.isNull) return
        val code = error.text("error_code") ?: "unknown"
        val msg = error.text("message") ?: ""
        if (code == "proof_token_required") {
            throw AppException.badRequest(
                "DATA_SOURCE_PERMISSION_DENIED",
                detail = "$venue requires EU SCA proof_token for this account; unattended API reads are blocked",
            )
        }
        failEnvelope(path, code, msg)
    }

    override fun openExposure(creds: ExchangeCredentials): Map<String, BigDecimal>? {
        // Try CFM positions first, then INTX. Both only return open positions; missing is fine.
        val exposure = mutableMapOf<String, BigDecimal>()
        try {
            val cfm = getJson(creds, PATH_CFM_POSITIONS).rows("positions")
            for (row in cfm) {
                val symbol = row.text(FIELD_PRODUCT_ID) ?: continue
                val size = row.dec(FIELD_AMOUNT) ?: row.dec(FIELD_SIZE) ?: continue
                exposure[symbol] = size
            }
        } catch (e: Exception) {
            log.debug("{} CFM positions unavailable: {}", venue, e.message)
        }
        return exposure.ifEmpty { null }
    }

    /** CFM futures positions; INTX perpetuals left the Advanced Trade API on 2026-10-01. */
    override fun fetchOpenPositions(credentials: ExchangeCredentials): List<OpenPositionRecord> {
        val rows = getJson(credentials, PATH_CFM_POSITIONS).rows("positions")
        val contractSizes = mutableMapOf<String, BigDecimal?>()
        return rows.mapNotNull { row ->
            val productId = row.text(FIELD_PRODUCT_ID) ?: return@mapNotNull null
            mapOpenPosition(row) { contractSizes.getOrPut(productId) { contractSize(credentials, productId) } }
        }
    }

    private fun contractSize(creds: ExchangeCredentials, productId: String): BigDecimal? =
        getJson(creds, "$PATH_PRODUCTS/$productId").path("future_product_details").dec(FIELD_CONTRACT_SIZE)
            ?.takeIf { it.signum() > 0 }

    // The contract size is looked up lazily, so empty rows cost no product request.
    private fun mapOpenPosition(row: JsonNode, contractSize: () -> BigDecimal?): OpenPositionRecord? {
        val productId = row.text(FIELD_PRODUCT_ID) ?: return null
        val contracts = row.dec(FIELD_CONTRACTS)?.abs()?.takeIf { it.signum() > 0 } ?: return null
        val side = when (row.text(FIELD_SIDE)?.uppercase()) {
            "LONG" -> PositionSide.LONG
            "SHORT" -> PositionSide.SHORT
            else -> return null
        }
        val perContract = contractSize() ?: run {
            log.warn("{}: no contract size for {}, open position skipped", venue, productId)
            return null
        }
        val symbol = normalizeSymbol(productId)
        return OpenPositionRecord(
            symbol = symbol,
            side = side,
            qty = contracts.multiply(perContract),
            entryPrice = row.dec(FIELD_AVG_ENTRY_PRICE),
            markPrice = row.dec(FIELD_CURRENT_PRICE),
            unrealizedPnl = row.dec(FIELD_UNREALIZED_PNL),
            leverage = null,
            margin = null,
            liquidationPrice = null,
            openedAt = null,
            currency = CFM_SETTLE_CURRENCY,
        )
    }

    /** The CFM futures cash balance; `unrealized_pnl` is reported apart from it. USD counts 1:1 with USDT. */
    override fun fetchBalance(credentials: ExchangeCredentials): BigDecimal =
        getJson(credentials, PATH_BALANCE_SUMMARY).path("balance_summary").path("cfm_usd_balance").dec(FIELD_VALUE)
            ?: throw AppException.badRequest("BALANCE_UNAVAILABLE", detail = "$venue returned no cfm_usd_balance")

    override fun fetchFills(creds: ExchangeCredentials, start: Instant, end: Instant): List<RawFill> {
        val out = mutableListOf<RawFill>()
        var cursor: String? = null
        var pages = 0
        val startMs = start.toEpochMilli().toString()
        val endMs = end.toEpochMilli().toString()
        while (pages < MAX_PAGES) {
            val params = mutableMapOf(
                "product_types" to "FUTURE",
                "start_sequence_timestamp" to startMs,
                "end_sequence_timestamp" to endMs,
                "limit" to PAGE_LIMIT.toString(),
            )
            cursor?.let { params["cursor"] = it }
            val root = getJson(creds, PATH_FILLS, params)
            val page = root.rows(FILL_PATHS)
            out += page.mapNotNull { mapFill(it) }
            pages++
            cursor = root.text("cursor")?.takeIf { it.isNotBlank() && page.isNotEmpty() } ?: break
            pace()
        }
        if (pages >= MAX_PAGES) {
            log.warn("{}: stopped after {} fill pages", venue, MAX_PAGES)
        }
        return out
    }

    private fun mapFill(n: JsonNode): RawFill? {
        val productId = n.text(FIELD_PRODUCT_ID) ?: return null
        val symbol = normalizeSymbol(productId)
        if (symbol.quote !in DOLLAR_QUOTES) return null
        val ts = n.instant(FIELD_TRADE_TIME) ?: return null
        val side = n.text(FIELD_SIDE)?.uppercase() ?: return null
        val price = n.dec(FIELD_PRICE) ?: return null
        val size = n.dec(FIELD_SIZE) ?: return null
        return RawFill(
            symbol = productId,
            ts = ts,
            buy = side == "BUY_SIDE" || side == "BUY",
            price = price,
            qty = size,
            fee = (n.dec(FIELD_COMMISSION) ?: BigDecimal.ZERO).abs(),
        )
    }

    override fun adjust(record: PositionRecord): PositionRecord {
        val quote = record.symbol.quote
        return if (quote in DOLLAR_QUOTES) record.copy(pnlCurrency = quote) else record
    }

    private companion object {
        const val PATH_FILLS = "/api/v3/brokerage/orders/historical/fills"
        const val PATH_BALANCE_SUMMARY = "/api/v3/brokerage/cfm/balance_summary"
        const val PATH_CFM_POSITIONS = "/api/v3/brokerage/cfm/positions"
        const val PATH_PRODUCTS = "/api/v3/brokerage/products"
        const val CFM_SETTLE_CURRENCY = "USD"
        const val PAGE_LIMIT = 100
        const val MAX_PAGES = 200

        val DOLLAR_QUOTES = setOf("USDC", "USD")
        val FILL_PATHS = listOf("fills", "fills_response.fills")

        val FIELD_PRODUCT_ID = listOf("product_id")
        val FIELD_SIDE = listOf("side")
        val FIELD_PRICE = listOf("price")
        val FIELD_SIZE = listOf("size", "amount")
        val FIELD_AMOUNT = listOf("amount", "size")
        val FIELD_COMMISSION = listOf("commission")
        val FIELD_TRADE_TIME = listOf("trade_time")
        val FIELD_VALUE = listOf("value")
        val FIELD_CONTRACTS = listOf("number_of_contracts")
        val FIELD_AVG_ENTRY_PRICE = listOf("avg_entry_price")
        val FIELD_CURRENT_PRICE = listOf("current_price")
        val FIELD_UNREALIZED_PNL = listOf("unrealized_pnl")
        val FIELD_CONTRACT_SIZE = listOf("contract_size")
    }
}
