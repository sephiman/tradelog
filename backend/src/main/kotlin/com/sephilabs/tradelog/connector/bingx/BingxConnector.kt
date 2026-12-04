// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.bingx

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
import java.time.Instant
import java.util.SortedMap

/** BingX USDT-M perpetuals, reconstructed from fills. ~30 days of history is all its API serves. */
@Component
class BingxConnector(
    props: AppProperties,
    mapper: ObjectMapper,
) : ReconstructingConnector(props.connectors.bingx, mapper), BalanceConnector, OpenPositionConnector {

    override val kind = SourceKind.BINGX

    override fun normalizeSymbol(raw: String): Symbol = Symbols.split(raw.substringBefore(GROUP_SEP))

    // BingX serves ~30 days of fills; 90 is a backstop well past that, and the empty-window streak
    // (~2 months of silence) normally ends the walk first.
    override val backfillDays = 90L
    override val pacingMs = 250L
    override val rateLimitCodes = setOf("100410") // "rate limited"
    override val authCodes = setOf("100413", "100001") // signature / api-key errors
    override val permissionCodes = setOf("100419", "100403") // permission denied

    /** BingX fills carry no PnL field, so it is derived from the volume-weighted leg prices. */
    override val derivePnlFromPrices = true

    override fun authorize(
        creds: ExchangeCredentials,
        method: String,
        path: String,
        query: SortedMap<String, String>,
    ): Auth {
        query["timestamp"] = Instant.now().toEpochMilli().toString()
        val canonical = query.entries.joinToString("&") { "${it.key}=${it.value}" }
        return Auth(
            query = mapOf("signature" to ExchangeSign.hmacSha256Hex(creds.apiSecret, canonical)),
            headers = mapOf("X-BX-APIKEY" to creds.apiKey),
        )
    }

    override fun checkEnvelope(root: JsonNode, path: String) {
        val code = root.path("code").asInt(0)
        if (code == 0) return
        failEnvelope(path, code.toString(), root.path("msg").asText(""))
    }

    override fun fetchFills(creds: ExchangeCredentials, start: Instant, end: Instant): List<RawFill> {
        val fills = fetchFillRows(creds, start, end)
        val skips = SkipTally()
        val mapped = mutableListOf<RawFill>()
        for (row in fills) skips.keep(row, mapFill(row), mapped)
        skips.report(log, venue, "in window $start..$end", fills.size)
        return mapped
    }

    /** Re-requests a window from its last fill until nothing new arrives: a reply holds at most 512 fills, oldest first. */
    internal fun fetchFillRows(creds: ExchangeCredentials, start: Instant, end: Instant): List<JsonNode> =
        pageThrough<Resume> { resume ->
            // `startTs` is exclusive: resume 1ms before the last fill and skip the rows already held at that instant.
            val from = resume?.lastTs?.minusMillis(1) ?: start
            val page = getJson(
                creds,
                PATH_FILLS,
                mapOf(
                    "startTs" to from.toEpochMilli().toString(),
                    "endTs" to end.toEpochMilli().toString(),
                ),
            ).rows(ROW_PATHS)
            val fresh = resume?.unseen(page) ?: page
            Page(fresh, Resume.after(resume, fresh))
        }

    /** Where a re-request of one window resumes: the last instant fetched and how many rows at it are held. */
    private class Resume(val lastTs: Instant, private val heldAtLastTs: Int) {

        /** Rows not yet held: everything after [lastTs], plus rows at it beyond the held count. */
        fun unseen(page: List<JsonNode>): List<JsonNode> {
            var seenAtLast = 0
            return page.filter { row ->
                val ts = row.instant(FIELD_TIME) ?: return@filter true // kept for the skip tally
                when {
                    ts.isBefore(lastTs) -> false
                    ts == lastTs -> seenAtLast++ >= heldAtLastTs
                    else -> true
                }
            }
        }

        companion object {
            /** Resume point once [fresh] rows were added; null when nothing was, which completes the window. */
            fun after(previous: Resume?, fresh: List<JsonNode>): Resume? {
                val stamps = fresh.mapNotNull { it.instant(FIELD_TIME) }
                val lastTs = stamps.maxOrNull() ?: return null
                val carried = if (previous?.lastTs == lastTs) previous.heldAtLastTs else 0
                return Resume(lastTs, carried + stamps.count { it == lastTs })
            }
        }
    }

    /** Open positions, signed and keyed like the fill groups, so a history that starts mid-position is anchored to what BingX still holds. */
    override fun openExposure(creds: ExchangeCredentials): Map<String, BigDecimal> {
        val exposure = mutableMapOf<String, BigDecimal>()
        for (row in getJson(creds, PATH_POSITIONS).rows(POSITION_ROW_PATHS)) {
            val symbol = row.text(FIELD_SYMBOL) ?: continue
            val side = row.text(FIELD_POSITION_SIDE)?.uppercase() ?: continue
            val amount = row.dec(FIELD_POSITION_AMT)?.abs() ?: continue // base coins, reported unsigned
            val signed = if (side == "SHORT") amount.negate() else amount
            exposure.merge("$symbol$GROUP_SEP$side", signed, BigDecimal::add)
            // One-way fills say BOTH, so the symbol is also netted under that key.
            exposure.merge("$symbol${GROUP_SEP}BOTH", signed, BigDecimal::add)
        }
        log.debug("{} open exposure: {}", venue, exposure)
        return exposure
    }

    /** USDT-M and USDC-M alike: without `currency` the endpoint lists every settlement coin. */
    override fun fetchOpenPositions(credentials: ExchangeCredentials): List<OpenPositionRecord> =
        getJson(credentials, PATH_POSITIONS).rows(POSITION_ROW_PATHS).mapNotNull(::toOpenPosition)

    private fun toOpenPosition(row: JsonNode): OpenPositionRecord? {
        val symbolRaw = row.text(FIELD_SYMBOL) ?: return null
        val amount = row.dec(FIELD_POSITION_AMT)?.takeIf { it.signum() != 0 } ?: return null
        val side = when (row.text(FIELD_POSITION_SIDE)?.uppercase()) {
            "LONG" -> PositionSide.LONG
            "SHORT" -> PositionSide.SHORT
            else -> if (amount.signum() < 0) PositionSide.SHORT else PositionSide.LONG
        }
        val symbol = normalizeSymbol(symbolRaw)
        return OpenPositionRecord(
            symbol = symbol,
            side = side,
            qty = amount.abs(), // base coins
            entryPrice = row.dec(FIELD_AVG_PRICE),
            markPrice = row.dec(FIELD_MARK_PRICE),
            unrealizedPnl = row.dec(FIELD_UNREALIZED),
            leverage = row.dec(FIELD_LEVERAGE),
            margin = row.dec(FIELD_INITIAL_MARGIN),
            liquidationPrice = row.dec(FIELD_LIQ_PRICE)?.takeIf { it.signum() > 0 }, // 0 when none applies
            openedAt = row.instant(FIELD_OPENED_AT),
            currency = row.text(FIELD_CURRENCY)?.uppercase() ?: symbol.quote,
        )
    }

    /** The perpetual swap account only: grid bots sit in a Strategy account this API cannot see. */
    override fun fetchBalance(credentials: ExchangeCredentials): BigDecimal =
        parseBalance(getJson(credentials, PATH_BALANCE))

    /** Test seam: `balance` is the wallet balance; `equity` adds the unrealized PnL. */
    internal fun parseBalance(root: JsonNode): BigDecimal {
        val data = root.path("data").takeIf { it.isArray }
            ?: throw AppException.badRequest("BALANCE_UNAVAILABLE", detail = "$venue: no balance list in the reply")
        return data
            .filter { it.text(FIELD_ASSET)?.uppercase() in STABLECOINS }
            .map {
                it.dec(FIELD_BALANCE)
                    ?: throw AppException.badRequest("BALANCE_UNAVAILABLE", detail = "$venue: unreadable ${it.text(FIELD_ASSET)} balance")
            }
            .fold(BigDecimal.ZERO, BigDecimal::add)
    }

    /** Test seam: map a raw `/trade/allFillOrders` body into fills, dropping unmappable rows. */
    internal fun mapFills(node: JsonNode): List<RawFill> =
        node.rows(ROW_PATHS).mapNotNull { (mapFill(it) as? Mapped.Ok)?.value }

    private fun mapFill(n: JsonNode): Mapped<RawFill> {
        val symbol = n.text(FIELD_SYMBOL) ?: return Mapped.Skip("no symbol")
        val ts = n.instant(FIELD_TIME) ?: return Mapped.Skip("no timestamp")
        val side = n.text(FIELD_SIDE)?.uppercase() ?: return Mapped.Skip("no side")
        val price = n.dec(FIELD_PRICE) ?: return Mapped.Skip("no price")
        // BingX fills carry no base-quantity field — `volume` is scaled (×1000 vs the exchange UI).
        // Derive the true base qty from the USDT notional `amount` ÷ price, which matches the UI.
        val notional = n.dec(FIELD_AMOUNT)
        val qty = if (notional != null && price.signum() > 0) notional.divide(price, MC)
        else n.dec(FIELD_QTY) ?: BigDecimal.ZERO
        val positionSide = n.text(FIELD_POSITION_SIDE)?.uppercase()
        return Mapped.Ok(
            RawFill(
                symbol = if (positionSide != null) "$symbol$GROUP_SEP$positionSide" else symbol,
                ts = ts,
                buy = side == "BUY",
                price = price,
                qty = qty,
                fee = (n.dec(FIELD_FEE) ?: BigDecimal.ZERO).abs(),
                realizedPnl = BigDecimal.ZERO, // computed from leg prices post-reconstruction
                reduces = reducesDeclaredBy(positionSide, side),
            ),
        )
    }

    /** Hedge mode names the position a fill belongs to, so selling a LONG (or buying a SHORT) can only reduce it. */
    private fun reducesDeclaredBy(positionSide: String?, side: String): Boolean? = when (positionSide) {
        "LONG" -> side == "SELL"
        "SHORT" -> side == "BUY"
        else -> null // one-way mode (`BOTH`) says nothing about intent
    }

    private companion object {
        const val PATH_FILLS = "/openApi/swap/v2/trade/allFillOrders"
        const val PATH_POSITIONS = "/openApi/swap/v2/user/positions"
        const val PATH_BALANCE = "/openApi/swap/v3/user/balance"

        /** Separates symbol from positionSide in the reconstruction grouping key. */
        const val GROUP_SEP = ' '

        val MC = MathContext(34, RoundingMode.HALF_EVEN) // for notional ÷ price → base qty

        val STABLECOINS = setOf("USDT", "USDC")
        val FIELD_ASSET = listOf("asset")
        val FIELD_BALANCE = listOf("balance")

        val ROW_PATHS = listOf("data", "data.fill_orders", "data.fillOrders", "data.orders")
        val POSITION_ROW_PATHS = listOf("data", "data.positions", "data.list")
        val FIELD_POSITION_AMT = listOf("positionAmt", "positionAmount")
        val FIELD_AVG_PRICE = listOf("avgPrice")
        val FIELD_MARK_PRICE = listOf("markPrice")
        val FIELD_UNREALIZED = listOf("unrealizedProfit")
        val FIELD_LEVERAGE = listOf("leverage")
        val FIELD_INITIAL_MARGIN = listOf("initialMargin")
        val FIELD_LIQ_PRICE = listOf("liquidationPrice")
        val FIELD_CURRENCY = listOf("currency")
        val FIELD_OPENED_AT = listOf("openTime", "createTime") // not in the documented reply; ccxt reads them if present
        val FIELD_SYMBOL = listOf("symbol")
        val FIELD_AMOUNT = listOf("amount") // fill notional in quote (USDT)
        val FIELD_SIDE = listOf("side")
        val FIELD_POSITION_SIDE = listOf("positionSide")
        val FIELD_PRICE = listOf("price", "avgPrice", "fillPrice")
        val FIELD_QTY = listOf("qty", "volume", "amount", "executedQty")
        val FIELD_FEE = listOf("commission", "fee")
        val FIELD_TIME = listOf("filledTm", "filledTime", "time", "tradeTime", "updateTime", "ctime")
    }
}
