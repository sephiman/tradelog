// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.gateio

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.sephilabs.tradelog.common.errors.AppException
import com.sephilabs.tradelog.config.AppProperties
import com.sephilabs.tradelog.connector.*
import com.sephilabs.tradelog.datasource.SourceKind
import com.sephilabs.tradelog.position.PositionSide
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.util.SortedMap

/**
 * Gate.io USDT perpetuals. `position_close` reports one row per flat-to-flat position with the PnL
 * already split the way this model stores it: `pnl_pnl` trading result, `pnl_fee` fees, `pnl_fund` funding.
 */
@Component
class GateioConnector(
    props: AppProperties,
    mapper: ObjectMapper,
) : ClosedPositionConnector(props.connectors.gateio, mapper, props), BalanceConnector, OpenPositionConnector {

    override val kind = SourceKind.GATEIO_FUTURES

    /** `BTC_USDT` → BTC/USDT, which the shared splitter already handles via the underscore. */
    override fun normalizeSymbol(raw: String): Symbol = Symbols.split(raw)

    override val pacingMs = 200L
    override val rateLimitCodes = setOf("TOO_MANY_REQUESTS", "REQUEST_RATE_LIMITED", "429")
    override val authCodes = setOf("INVALID_KEY", "INVALID_SIGNATURE", "AUTHENTICATION_FAILED", "INVALID_CREDENTIALS")
    override val permissionCodes = setOf("FORBIDDEN", "READ_ONLY", "MISSING_REQUIRED_HEADER")

    /** `quanto_multiplier` is the base amount per contract; Gate publishes it without authentication. */
    private val contractSizes = Memo(Duration.ofHours(6)) {
        ContractSizes.from(
            publicJson("$PREFIX/futures/$SETTLE/contracts"),
            rowPaths = listOf(""),
            symbolKeys = FIELD_CONTRACT,
            sizeKeys = FIELD_MULTIPLIER,
        ).also { log.debug("Gate.io contracts: {} sized", it.size) }
    }

    override fun authorize(
        creds: ExchangeCredentials,
        method: String,
        path: String,
        query: SortedMap<String, String>,
    ): Auth {
        val queryString = query.entries.joinToString("&") { "${it.key}=${it.value}" }
        val timestamp = Instant.now().epochSecond.toString()
        val payload = listOf(
            method.uppercase(),
            path,
            queryString,
            ExchangeSign.sha512Hex(""), // no body on a GET, but the digest is still part of the message
            timestamp,
        ).joinToString("\n")
        return Auth(
            headers = mapOf(
                "KEY" to creds.apiKey,
                "SIGN" to ExchangeSign.hmacSha512Hex(creds.apiSecret, payload),
                "Timestamp" to timestamp,
                "Accept" to "application/json",
            ),
        )
    }

    override fun checkEnvelope(root: JsonNode, path: String) {
        // A successful list response is a bare JSON array; only an error is an object with a label.
        if (root.isArray) return
        val label = root.text(FIELD_ERROR_LABEL) ?: return
        failEnvelope(path, label, root.path("message").asText(""))
    }

    /** Offset paging: Gate has no cursor here, and a short page is the last one. */
    override fun fetchRows(creds: ExchangeCredentials, since: Instant?): List<JsonNode> =
        pageThrough<Int>(maxPages = MAX_PAGES) { offset ->
            val params = sortedMapOf(
                "limit" to LIMIT.toString(),
                "offset" to (offset ?: 0).toString(),
            )
            since?.let { params["from"] = it.epochSecond.toString() }
            val rows = getJson(creds, pathHistory, params).rows(ROW_PATHS)
            Page(rows, if (rows.size < LIMIT) null else (offset ?: 0) + LIMIT)
        }

    /** `total` is the classic futures wallet: deposits, realized PnL, fees and funding, excluding unrealized PnL. */
    override fun fetchBalance(credentials: ExchangeCredentials): BigDecimal =
        getJson(credentials, pathAccount).dec(FIELD_TOTAL)
            ?: throw AppException.badRequest("BALANCE_UNAVAILABLE", detail = "$venue futures account has no `total`")

    /** `holding=true` lists only real positions; with no `positions_limit` Gate returns them all at once. */
    override fun fetchOpenPositions(credentials: ExchangeCredentials): List<OpenPositionRecord> {
        val root = getJson(credentials, pathPositions, mapOf("holding" to "true"))
        if (root.rows(ROW_PATHS).isEmpty()) return emptyList()
        return mapOpenRows(root, contractSizes.get())
    }

    /** Test seam: map a raw `positions` body with explicit contract sizes. */
    internal fun mapOpenRows(node: JsonNode, sizes: ContractSizes): List<OpenPositionRecord> =
        node.rows(ROW_PATHS).mapNotNull { mapOpenPosition(it, sizes) }

    private fun mapOpenPosition(row: JsonNode, sizes: ContractSizes): OpenPositionRecord? {
        val contract = row.text(FIELD_CONTRACT) ?: return null
        val contracts = row.dec(FIELD_SIZE)?.takeIf { it.signum() != 0 } ?: return null
        // Single mode signs `size`; dual mode also names the leg in `mode`.
        val short = contracts.signum() < 0 || row.text(FIELD_MODE)?.lowercase() == MODE_DUAL_SHORT
        return OpenPositionRecord(
            symbol = normalizeSymbol(contract),
            side = if (short) PositionSide.SHORT else PositionSide.LONG,
            qty = contracts.abs().multiply(sizes.of(contract)),
            entryPrice = row.dec(FIELD_ENTRY_PRICE)?.takeIf { it.signum() > 0 },
            markPrice = row.dec(FIELD_MARK_PRICE)?.takeIf { it.signum() > 0 },
            unrealizedPnl = row.dec(FIELD_UNREALISED_PNL),
            leverage = leverageOf(row),
            margin = row.dec(FIELD_MARGIN),
            liquidationPrice = row.dec(FIELD_LIQ_PRICE)?.takeIf { it.signum() > 0 },
            openedAt = row.instant(FIELD_POSITION_OPEN_TIME)?.takeIf { it.epochSecond > 0 },
            currency = SETTLE.uppercase(),
        )
    }

    /** `lever` is replacing the pair below; `leverage` 0 means cross, whose leverage is `cross_leverage_limit`. */
    private fun leverageOf(row: JsonNode): BigDecimal? =
        row.dec(FIELD_LEVER)?.takeIf { it.signum() > 0 }
            ?: row.dec(FIELD_LEVERAGE)?.takeIf { it.signum() > 0 }
            ?: row.dec(FIELD_CROSS_LEVERAGE_LIMIT)?.takeIf { it.signum() > 0 }

    /** Test seam: map a raw `position_close` body with explicit contract sizes. */
    internal fun mapRows(node: JsonNode, sizes: ContractSizes): List<PositionRecord> =
        node.rows(ROW_PATHS).mapNotNull { (mapPosition(it, sizes) as? Mapped.Ok)?.value }

    override fun mapPosition(row: JsonNode): Mapped<PositionRecord> = mapPosition(row, contractSizes.get())

    private fun mapPosition(row: JsonNode, sizes: ContractSizes): Mapped<PositionRecord> {
        val contract = row.text(FIELD_CONTRACT) ?: return Mapped.Skip("no contract")
        // `time` is fractional epoch seconds, which the shared timestamp reader keeps to the millisecond.
        val closedAt = row.instant(FIELD_CLOSE_TIME) ?: return Mapped.Skip("no close time")
        val openedAt = row.instant(FIELD_OPEN_TIME) ?: closedAt
        val side = if (row.text(FIELD_SIDE)?.lowercase() == "short") PositionSide.SHORT else PositionSide.LONG

        val longPrice = row.dec(FIELD_LONG_PRICE) ?: BigDecimal.ZERO
        val shortPrice = row.dec(FIELD_SHORT_PRICE) ?: BigDecimal.ZERO
        // For a long, long_price opened and short_price closed it; for a short it is the other way round.
        val entry = if (side == PositionSide.LONG) longPrice else shortPrice
        val exit = if (side == PositionSide.LONG) shortPrice else longPrice

        // Gate reports the components directly. `pnl_fee` and `pnl_fund` are negative when charged, so
        // fees become a non-negative cost and funding a signed one; net then derives back to `pnl`.
        val gross = row.dec(FIELD_PNL_TRADE) ?: BigDecimal.ZERO
        val fee = row.dec(FIELD_PNL_FEE) ?: BigDecimal.ZERO
        val funding = row.dec(FIELD_PNL_FUND) ?: BigDecimal.ZERO
        val contracts = (row.dec(FIELD_ACCUM_SIZE) ?: row.dec(FIELD_MAX_SIZE) ?: BigDecimal.ZERO).abs()
        return Mapped.Ok(
            PositionRecord(
                externalId = externalId(contract, openedAt, closedAt, side),
                symbol = normalizeSymbol(contract),
                side = side,
                openedAt = openedAt,
                closedAt = closedAt,
                qty = contracts.multiply(sizes.of(contract)),
                entryPrice = entry,
                exitPrice = exit,
                realizedPnl = gross,
                fees = fee.abs(),
                funding = funding.negate(),
                fills = emptyList(),
                raw = row.toString(),
            ),
        )
    }

    /** Gate gives no position id; these four inputs are lifecycle properties, so re-syncs match. */
    private fun externalId(contract: String, openedAt: Instant, closedAt: Instant, side: PositionSide): String =
        "$contract-${openedAt.toEpochMilli()}-${closedAt.toEpochMilli()}-${side.name.first()}"

    private val pathHistory: String get() = "$PREFIX/futures/$SETTLE/position_close"
    private val pathAccount: String get() = "$PREFIX/futures/$SETTLE/accounts"
    private val pathPositions: String get() = "$PREFIX/futures/$SETTLE/positions"

    private companion object {
        const val PREFIX = "/api/v4"
        const val SETTLE = "usdt"
        const val LIMIT = 100
        const val MAX_PAGES = 100
        const val MODE_DUAL_SHORT = "dual_short"

        /** A successful list response is the array itself, so the row path is the document root. */
        val ROW_PATHS = listOf("")

        val FIELD_CONTRACT = listOf("contract", "name")
        val FIELD_SIDE = listOf("side")
        val FIELD_CLOSE_TIME = listOf("time")
        val FIELD_OPEN_TIME = listOf("first_open_time")
        val FIELD_LONG_PRICE = listOf("long_price")
        val FIELD_SHORT_PRICE = listOf("short_price")
        val FIELD_ACCUM_SIZE = listOf("accum_size")
        val FIELD_MAX_SIZE = listOf("max_size")
        val FIELD_PNL_TRADE = listOf("pnl_pnl")
        val FIELD_PNL_FEE = listOf("pnl_fee")
        val FIELD_PNL_FUND = listOf("pnl_fund")
        val FIELD_MULTIPLIER = listOf("quanto_multiplier")
        val FIELD_ERROR_LABEL = listOf("label")
        val FIELD_TOTAL = listOf("total")
        val FIELD_SIZE = listOf("size")
        val FIELD_MODE = listOf("mode")
        val FIELD_ENTRY_PRICE = listOf("entry_price")
        val FIELD_MARK_PRICE = listOf("mark_price")
        val FIELD_UNREALISED_PNL = listOf("unrealised_pnl")
        val FIELD_LEVER = listOf("lever")
        val FIELD_LEVERAGE = listOf("leverage")
        val FIELD_CROSS_LEVERAGE_LIMIT = listOf("cross_leverage_limit")
        val FIELD_MARGIN = listOf("margin")
        val FIELD_LIQ_PRICE = listOf("liq_price", "liquidation_price")
        val FIELD_POSITION_OPEN_TIME = listOf("open_time")
    }
}
