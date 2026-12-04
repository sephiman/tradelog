// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.kucoin

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.sephilabs.tradelog.common.errors.AppException
import com.sephilabs.tradelog.config.AppProperties
import com.sephilabs.tradelog.connector.*
import com.sephilabs.tradelog.datasource.SourceKind
import com.sephilabs.tradelog.position.PositionSide
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.SortedMap

/**
 * KuCoin Futures closed positions, on its own host. Two quirks: `pnl` is NET of everything, so the
 * gross is backed out; and the endpoint reports no size at all, so quantity is derived from the money.
 */
@Component
class KucoinConnector(
    props: AppProperties,
    mapper: ObjectMapper,
) : ClosedPositionConnector(props.connectors.kucoin, mapper, props), BalanceConnector, OpenPositionConnector {

    override val kind = SourceKind.KUCOIN_FUTURES

    /** `XBTUSDTM` → BTC/USDT: drop the perpetual `M` suffix and KuCoin's `XBT` for bitcoin. */
    override fun normalizeSymbol(raw: String): Symbol {
        val base = raw.uppercase().removeSuffix(PERP_SUFFIX).replace(XBT, BTC)
        return Symbols.split(base)
    }

    override val pacingMs = 250L
    override val rateLimitCodes = setOf("429000", "1015", "429")
    override val authCodes = setOf("400001", "400002", "400003", "400004", "400005", "400006", "400007", "411100")
    override val permissionCodes = setOf("400008", "403000")

    /** `multiplier` is the base amount per contract, from KuCoin's public active-contracts listing. */
    private val contractSizes = Memo(Duration.ofHours(6)) {
        ContractSizes.from(
            publicJson(PATH_CONTRACTS),
            rowPaths = listOf("data"),
            symbolKeys = FIELD_SYMBOL,
            sizeKeys = FIELD_MULTIPLIER,
        ).also { log.debug("KuCoin contracts: {} sized", it.size) }
    }

    override fun authorize(
        creds: ExchangeCredentials,
        method: String,
        path: String,
        query: SortedMap<String, String>,
    ): Auth {
        val queryString = query.entries.joinToString("&") { "${it.key}=${it.value}" }
        val endpoint = if (queryString.isEmpty()) path else "$path?$queryString"
        val timestamp = Instant.now().toEpochMilli().toString()
        return Auth(
            headers = mapOf(
                "KC-API-KEY" to creds.apiKey,
                "KC-API-SIGN" to ExchangeSign.hmacSha256Base64(creds.apiSecret, timestamp + method.uppercase() + endpoint),
                "KC-API-TIMESTAMP" to timestamp,
                // v2 keys send the passphrase signed rather than in the clear.
                "KC-API-PASSPHRASE" to ExchangeSign.hmacSha256Base64(creds.apiSecret, requirePassphrase(creds)),
                "KC-API-KEY-VERSION" to "2",
                "Content-Type" to "application/json",
            ),
        )
    }

    override fun checkEnvelope(root: JsonNode, path: String) {
        val code = root.text(FIELD_CODE) ?: return
        if (code == SUCCESS_CODE) return
        failEnvelope(path, code, root.path("msg").asText(root.path("message").asText("")))
    }

    /** 7-day windows back to the retention floor, each paged by page number. */
    override fun fetchRows(creds: ExchangeCredentials, since: Instant?): List<JsonNode> {
        val now = Instant.now()
        val retention = now.minus(RETENTION_DAYS, ChronoUnit.DAYS)
        val floor = since?.coerceAtLeast(retention) ?: retention
        val out = mutableListOf<JsonNode>()
        var windowEnd = now
        var windows = 0
        while (windowEnd.isAfter(floor) && windows < MAX_WINDOWS) {
            val windowStart = maxOf(windowEnd.minus(WINDOW_DAYS, ChronoUnit.DAYS), floor)
            out += fetchWindow(creds, windowStart, windowEnd)
            windows++
            windowEnd = windowStart
            pace(windowEnd.isAfter(floor))
        }
        return out
    }

    private fun fetchWindow(creds: ExchangeCredentials, start: Instant, end: Instant): List<JsonNode> =
        pageThrough<Int>(maxPages = MAX_PAGES) { page ->
            val current = page ?: 1
            val root = getJson(
                creds,
                PATH_HISTORY,
                sortedMapOf(
                    "from" to start.toEpochMilli().toString(),
                    "to" to end.toEpochMilli().toString(),
                    "limit" to LIMIT.toString(),
                    "pageId" to current.toString(),
                ),
            )
            val rows = root.rows(ROW_PATHS)
            val totalPages = root.path("data").int(FIELD_TOTAL_PAGE) ?: Int.MAX_VALUE
            Page(rows, (current + 1).takeIf { rows.isNotEmpty() && current < totalPages })
        }

    /** The overview is per settlement currency, so USDT and USDC margin are read separately and summed. */
    override fun fetchBalance(credentials: ExchangeCredentials): BigDecimal =
        STABLECOINS.fold(BigDecimal.ZERO) { sum, currency ->
            sum + parseBalance(getJson(credentials, PATH_OVERVIEW, sortedMapOf("currency" to currency)))
        }

    /** `accountEquity` = `marginBalance` + `unrealisedPNL`, so the wallet is equity minus the uPnL. */
    internal fun parseBalance(root: JsonNode): BigDecimal {
        val data = root.path("data")
        val equity = data.dec(FIELD_EQUITY)
            ?: throw AppException.badRequest("BALANCE_UNAVAILABLE", detail = "$venue account overview has no `accountEquity`")
        return equity - (data.dec(FIELD_UNREALISED) ?: BigDecimal.ZERO)
    }

    /** One unpaged read: with no `currency` filter KuCoin lists every open position. */
    override fun fetchOpenPositions(credentials: ExchangeCredentials): List<OpenPositionRecord> {
        val root = getJson(credentials, PATH_POSITIONS)
        if (root.rows(ROW_OPEN).isEmpty()) return emptyList()
        return mapOpenRows(root, contractSizes.get())
    }

    /** Test seam: map a raw positions body with explicit contract sizes. */
    internal fun mapOpenRows(node: JsonNode, sizes: ContractSizes): List<OpenPositionRecord> =
        node.rows(ROW_OPEN).mapNotNull { mapOpenPosition(it, sizes) }

    private fun mapOpenPosition(row: JsonNode, sizes: ContractSizes): OpenPositionRecord? {
        val symbolRaw = row.text(FIELD_SYMBOL) ?: return null
        if (row.text(FIELD_IS_OPEN)?.toBooleanStrictOrNull() == false) return null
        // Inverse contracts are sized in USD, not base, so only linear ones scale into base.
        if (row.text(FIELD_IS_INVERSE)?.toBooleanStrictOrNull() == true) return null
        val contracts = row.dec(FIELD_CURRENT_QTY)?.takeIf { it.signum() != 0 } ?: return null
        val symbol = normalizeSymbol(symbolRaw)
        return OpenPositionRecord(
            symbol = symbol,
            side = openSide(row, contracts),
            qty = contracts.abs().multiply(sizes.of(symbolRaw)),
            entryPrice = row.dec(FIELD_AVG_ENTRY_PX)?.takeIf { it.signum() > 0 },
            markPrice = row.dec(FIELD_MARK_PX)?.takeIf { it.signum() > 0 },
            unrealizedPnl = row.dec(FIELD_UNREALISED_PNL),
            leverage = row.dec(FIELD_LEVERAGE)?.takeIf { it.signum() > 0 },
            margin = row.dec(FIELD_POS_MARGIN),
            liquidationPrice = row.dec(FIELD_LIQ_PX)?.takeIf { it.signum() > 0 },
            openedAt = row.instant(FIELD_OPENING_TIME),
            currency = row.text(FIELD_SETTLE)?.uppercase() ?: symbol.quote,
        )
    }

    /** Hedge mode names the leg in `positionSide`; one-way mode (`BOTH`) signs `currentQty` instead. */
    private fun openSide(row: JsonNode, contracts: BigDecimal): PositionSide =
        when (row.text(FIELD_POSITION_SIDE)?.uppercase()) {
            "LONG" -> PositionSide.LONG
            "SHORT" -> PositionSide.SHORT
            else -> if (contracts.signum() < 0) PositionSide.SHORT else PositionSide.LONG
        }

    /** Test seam: map a raw history-positions body. */
    internal fun mapRows(node: JsonNode): List<PositionRecord> =
        node.rows(ROW_PATHS).mapNotNull { (mapPosition(it) as? Mapped.Ok)?.value }

    override fun mapPosition(row: JsonNode): Mapped<PositionRecord> {
        val symbolRaw = row.text(FIELD_SYMBOL) ?: return Mapped.Skip("no symbol")
        val externalId = row.text(FIELD_CLOSE_ID) ?: return Mapped.Skip("no closeId")
        val openedAt = row.instant(FIELD_OPEN_TIME) ?: return Mapped.Skip("no open time")
        val closedAt = row.instant(FIELD_CLOSE_TIME) ?: openedAt
        val settle = row.text(FIELD_SETTLE)?.uppercase()
        if (settle != null && settle != SETTLE_USDT) return Mapped.Skip("not USDT-settled ($settle)")

        val net = row.dec(FIELD_PNL) ?: BigDecimal.ZERO
        val fees = (row.dec(FIELD_TRADE_FEE) ?: BigDecimal.ZERO).abs()
        // Documented as "funding fees paid/received"; negative when paid, so negated into a signed cost.
        val funding = (row.dec(FIELD_FUNDING_FEE) ?: BigDecimal.ZERO).negate()
        val gross = net.add(fees).add(funding)

        val side = parseSide(row) ?: return Mapped.Skip("no side")
        val entry = row.dec(FIELD_OPEN_PX) ?: BigDecimal.ZERO
        val exit = row.dec(FIELD_CLOSE_PX) ?: BigDecimal.ZERO
        return Mapped.Ok(
            PositionRecord(
                externalId = externalId,
                symbol = normalizeSymbol(symbolRaw),
                side = side,
                openedAt = openedAt,
                closedAt = closedAt,
                qty = derivedQty(side, entry, exit, gross),
                entryPrice = entry,
                exitPrice = exit,
                realizedPnl = gross,
                fees = fees,
                funding = funding,
                fills = emptyList(),
                raw = row.toString(),
            ),
        )
    }

    /** `side` is LONG/SHORT; older payloads only carry `type` as CLOSE_LONG / CLOSE_SHORT. */
    private fun parseSide(row: JsonNode): PositionSide? {
        val raw = row.text(FIELD_SIDE) ?: row.text(FIELD_TYPE) ?: return null
        return if (raw.uppercase().contains("SHORT")) PositionSide.SHORT else PositionSide.LONG
    }

    /** Quantity from the money: exact for a linear perp, undefined (zero) when entry == exit. */
    private fun derivedQty(side: PositionSide, entry: BigDecimal, exit: BigDecimal, gross: BigDecimal): BigDecimal {
        val move = if (side == PositionSide.LONG) exit.subtract(entry) else entry.subtract(exit)
        if (move.signum() == 0) return BigDecimal.ZERO
        return gross.divide(move, MC).abs()
    }

    private companion object {
        const val PATH_HISTORY = "/api/v1/history-positions"
        const val PATH_OVERVIEW = "/api/v1/account-overview"
        const val PATH_POSITIONS = "/api/v1/positions"
        const val PATH_CONTRACTS = "/api/v1/contracts/active"
        const val SUCCESS_CODE = "200000"
        const val LIMIT = 200
        const val MAX_PAGES = 50
        const val WINDOW_DAYS = 7L // maximum span for one request
        const val RETENTION_DAYS = 90L // "retained in the system for up to three months"
        const val MAX_WINDOWS = 16
        const val SETTLE_USDT = "USDT"
        const val PERP_SUFFIX = "M"
        const val XBT = "XBT"
        const val BTC = "BTC"

        val MC = MathContext(34, RoundingMode.HALF_EVEN)

        val ROW_PATHS = listOf("data.items", "data.dataList", "data")
        val FIELD_CODE = listOf("code")
        val FIELD_SYMBOL = listOf("symbol")
        val FIELD_CLOSE_ID = listOf("closeId", "id")
        val FIELD_SETTLE = listOf("settleCurrency")
        val FIELD_SIDE = listOf("side")
        val FIELD_TYPE = listOf("type")
        val FIELD_OPEN_TIME = listOf("openTime")
        val FIELD_CLOSE_TIME = listOf("closeTime")
        val FIELD_OPEN_PX = listOf("openPrice")
        val FIELD_CLOSE_PX = listOf("closePrice")
        val FIELD_PNL = listOf("pnl")
        val FIELD_TRADE_FEE = listOf("tradeFee")
        val FIELD_FUNDING_FEE = listOf("fundingFee")
        val FIELD_TOTAL_PAGE = listOf("totalPage")
        val STABLECOINS = listOf("USDT", "USDC")
        val FIELD_EQUITY = listOf("accountEquity")
        val FIELD_UNREALISED = listOf("unrealisedPNL") // formula from KuCoin's legacy docs (verify)
        val ROW_OPEN = listOf("data")
        val FIELD_MULTIPLIER = listOf("multiplier")
        val FIELD_IS_OPEN = listOf("isOpen")
        val FIELD_IS_INVERSE = listOf("isInverse")
        val FIELD_CURRENT_QTY = listOf("currentQty")
        val FIELD_POSITION_SIDE = listOf("positionSide")
        val FIELD_AVG_ENTRY_PX = listOf("avgEntryPrice")
        val FIELD_MARK_PX = listOf("markPrice")
        val FIELD_UNREALISED_PNL = listOf("unrealisedPnl")
        // `leverage` is the set leverage on current payloads; `realLeverage` the effective one on older ones.
        val FIELD_LEVERAGE = listOf("leverage", "realLeverage")
        val FIELD_POS_MARGIN = listOf("posMargin")
        val FIELD_LIQ_PX = listOf("liquidationPrice")
        val FIELD_OPENING_TIME = listOf("openingTimestamp")
    }
}
