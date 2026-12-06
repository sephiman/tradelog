// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.pionex

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.sephilabs.tradelog.config.AppProperties
import com.sephilabs.tradelog.connector.*
import com.sephilabs.tradelog.datasource.SourceKind
import com.sephilabs.tradelog.position.FillAction
import com.sephilabs.tradelog.position.FillSide
import com.sephilabs.tradelog.position.PositionSide
import java.math.BigDecimal
import java.math.MathContext
import java.time.Duration
import java.time.Instant

/**
 * Hand-placed Pionex USDT-M perpetuals. Pionex's closed positions carry no PnL or fees, so PnL is
 * long cost vs short proceeds, fees are summed from the fills inside the position's lifetime and
 * funding from the funding history. Not a source of its own: [PionexConnector] runs it beside the
 * bots, on its own watermark.
 */
class PionexFuturesConnector(
    props: AppProperties,
    mapper: ObjectMapper,
) : PionexRestConnector(props, mapper), OpenPositionConnector {

    override val kind = SourceKind.PIONEX

    override fun normalizeSymbol(raw: String): Symbol {
        val bare = PERP_SUFFIXES.fold(raw.trim().uppercase()) { s, suffix -> s.removeSuffix(suffix) }
        val pair = Symbols.split(bare)
        return Symbol(pair.base.removeSuffix(DOT_PERP), pair.quote.removeSuffix(DOT_PERP))
    }

    /** One bundle per closed position: the position plus the fills and funding that fall inside it. */
    override fun fetchRows(creds: ExchangeCredentials, since: Instant?): List<JsonNode> {
        val positions = walkBack(POSITION_LIMIT, FIELD_POSITION_ID, FIELD_UPDATE_TIME, end = null) { end ->
            getJson(creds, PATH_HISTORY_POSITIONS, window(POSITION_LIMIT, since, end)).rows(ROW_POSITIONS)
        }
        val spans = positions.mapNotNull(Span::of)
        if (spans.isEmpty()) return assemble(positions, emptyList(), emptyList()) { _, _ -> null }

        val from = spans.minOf { it.open }.minus(FILL_SLACK)
        val to = spans.maxOf { it.close }.plus(FILL_SLACK)
        val funding = walkBack(PAGE_LIMIT, null, FIELD_TIMESTAMP, to) { end ->
            getJson(creds, PATH_FUNDING, window(PAGE_LIMIT, from, end)).rows(ROW_FUNDING)
        }
        val fills = spans.groupBy { it.symbol }.flatMap { (symbol, ofSymbol) ->
            val start = ofSymbol.minOf { it.open }.minus(FILL_SLACK)
            walkBack(PAGE_LIMIT, FIELD_FILL_ID, FIELD_TIMESTAMP, ofSymbol.maxOf { it.close }.plus(FILL_SLACK)) { end ->
                getJson(creds, PATH_FILLS, window(PAGE_LIMIT, start, end) + ("symbol" to symbol)).rows(ROW_FILLS)
            }
        }
        val orderSides = mutableMapOf<String, PositionSide?>()
        return assemble(positions, fills, funding) { symbol, orderId ->
            if (orderId !in orderSides) orderSides[orderId] = orderSide(creds, symbol, orderId)
            orderSides[orderId]
        }
    }

    private fun window(limit: Int, start: Instant?, end: Instant?): Map<String, String> = buildMap {
        put("limit", limit.toString())
        start?.let { put("startTime", it.toEpochMilli().toString()) }
        end?.let { put("endTime", it.toEpochMilli().toString()) }
    }

    /**
     * Newest-first reads with no cursor: each next page ends at the oldest time seen, inclusive, so
     * rows sharing that millisecond are not lost; repeats are dropped by id (or by content).
     */
    private fun walkBack(
        limit: Int,
        idField: List<String>?,
        timeField: List<String>,
        end: Instant?,
        page: (Instant?) -> List<JsonNode>,
    ): List<JsonNode> {
        val seen = LinkedHashMap<String, JsonNode>()
        var cursor = end
        repeat(MAX_PAGES) {
            val rows = page(cursor)
            val added = rows.count { row -> seen.putIfAbsent(idField?.let(row::text) ?: row.toString(), row) == null }
            if (rows.size < limit || added == 0) return seen.values.toList()
            cursor = rows.mapNotNull { it.instant(timeField) }.minOrNull() ?: return seen.values.toList()
            pace()
        }
        log.warn("{}: stopped after the {}-page cap with more data available", venue, MAX_PAGES)
        return seen.values.toList()
    }

    /** The side of the hedge-mode position an order belonged to; only asked for fills two positions could claim. */
    private fun orderSide(creds: ExchangeCredentials, symbol: String, orderId: String): PositionSide? =
        runCatching {
            sideOf(getJson(creds, PATH_ORDER, mapOf("symbol" to symbol, "orderId" to orderId)).path("data").text(FIELD_POSITION_SIDE))
        }.onFailure { log.warn("{}: order {} lookup failed: {}", venue, orderId, it.message) }.getOrNull()

    /**
     * Gives each fill and funding payment to the position it belongs to. Ties between positions
     * on one symbol (hedge mode, or a close and reopen within the slack) go to the exact time
     * window, then the order's position side, then the funding sign, then the latest-opened.
     */
    internal fun assemble(
        positions: List<JsonNode>,
        fills: List<JsonNode>,
        funding: List<JsonNode>,
        orderSide: (symbol: String, orderId: String) -> PositionSide?,
    ): List<JsonNode> {
        val spans = positions.mapNotNull(Span::of)
        val fillsOf = spans.associateWith { mutableListOf<JsonNode>() }
        val fundingOf = spans.associateWith { mutableListOf<JsonNode>() }

        for (fill in fills) fillOwner(spans, fill, orderSide)?.let { fillsOf.getValue(it).add(fill) }
        for (payment in funding) fundingOwner(spans, payment)?.let { fundingOf.getValue(it).add(payment) }

        return positions.map { row ->
            val span = spans.firstOrNull { it.row === row }
            mapper.createObjectNode().apply {
                set<JsonNode>(KEY_POSITION, row)
                putArray(KEY_FILLS).addAll(span?.let(fillsOf::getValue).orEmpty())
                putArray(KEY_FUNDING).addAll(span?.let(fundingOf::getValue).orEmpty())
            }
        }
    }

    private fun fillOwner(spans: List<Span>, fill: JsonNode, orderSide: (String, String) -> PositionSide?): Span? {
        val symbol = fill.text(FIELD_SYMBOL) ?: return null
        val ts = fill.instant(FIELD_TIMESTAMP) ?: return null
        val near = spans.filter { it.symbol == symbol && it.covers(ts, FILL_SLACK) }
        val inside = narrow(near) { it.covers(ts, Duration.ZERO) }
        val side = if (inside.size > 1) fill.text(FIELD_ORDER_ID)?.let { orderSide(symbol, it) } else null
        return (if (side != null) narrow(inside) { it.side == side } else inside).maxByOrNull { it.open }
    }

    private fun fundingOwner(spans: List<Span>, payment: JsonNode): Span? {
        val symbol = payment.text(FIELD_SYMBOL) ?: return null
        val ts = payment.instant(FIELD_TIMESTAMP) ?: return null
        val mode = payment.text(FIELD_ISOLATED_MODE)
        val covering = spans.filter { it.symbol == symbol && it.covers(ts, Duration.ZERO) }
        val sameMode = if (mode != null) narrow(covering) { it.isolatedMode == null || it.isolatedMode == mode } else covering
        val side = if (sameMode.size > 1) fundingSide(payment) else null
        return (if (side != null) narrow(sameMode) { it.side == side } else sameMode).maxByOrNull { it.open }
    }

    /** Applies [keep] only to break a tie, and never down to nothing. */
    private fun narrow(spans: List<Span>, keep: (Span) -> Boolean): List<Span> =
        if (spans.size > 1) spans.filter(keep).ifEmpty { spans } else spans

    override fun mapPosition(row: JsonNode): Mapped<PositionRecord> {
        val position = row.path(KEY_POSITION)
        // Prefixed so a position id can never meet a bot id in the same source.
        val externalId = position.text(FIELD_POSITION_ID)?.let { "$ID_PREFIX$it" } ?: return Mapped.Skip("no position id")
        val symbolRaw = position.text(FIELD_SYMBOL) ?: return Mapped.Skip("no symbol")
        val side = sideOf(position.text(FIELD_POSITION_SIDE)) ?: return Mapped.Skip("no position side")
        val openedAt = position.instant(FIELD_CREATE_TIME) ?: return Mapped.Skip("no create time")
        val closedAt = position.instant(FIELD_UPDATE_TIME) ?: return Mapped.Skip("no update time")
        val symbol = normalizeSymbol(symbolRaw)

        // Pionex signs these as cash flow (long cost and short size come negative); only magnitudes are used.
        val long = Leg(position.magnitude(FIELD_SIZE_LONG), position.magnitude(FIELD_AMOUNT_LONG))
        val short = Leg(position.magnitude(FIELD_SIZE_SHORT), position.magnitude(FIELD_AMOUNT_SHORT))
        val opening = if (side == PositionSide.LONG) long else short
        var closing = if (side == PositionSide.LONG) short else long
        if (opening.size.signum() <= 0) return Mapped.Skip("no opening size")

        // A liquidation may be reported beside the closing leg rather than inside it.
        val liquidated = position.dec(FIELD_SIZE_LIQUIDATED)?.abs()?.takeIf { it.signum() > 0 }
        if (liquidated != null && closing.size < opening.size) {
            closing = Leg(closing.size + liquidated, closing.amount + position.magnitude(FIELD_AMOUNT_LIQUIDATED))
        }
        val gross = if (side == PositionSide.LONG) closing.amount - opening.amount else opening.amount - closing.amount

        val fills = row.path(KEY_FILLS).toList().sortedBy { it.instant(FIELD_TIMESTAMP) }
        val (fees, foreignFees) = fills.partition { it.text(FIELD_FEE_COIN)?.uppercase()?.let { c -> c == symbol.quote } ?: true }
        val payments = row.path(KEY_FUNDING).toList()
        val (funding, foreignFunding) = payments.partition { it.text(FIELD_FUNDING_COIN)?.uppercase()?.let { c -> c == symbol.quote } ?: true }

        val notes = buildList {
            if (liquidated != null) add("liquidated")
            if (closing.size.compareTo(opening.size) != 0) add("closed ${closing.size} of ${opening.size}")
            if (foreignFees.isNotEmpty() || foreignFunding.isNotEmpty()) add("some fees or funding not in ${symbol.quote}, left out")
        }
        return Mapped.Ok(
            PositionRecord(
                externalId = externalId,
                symbol = symbol,
                side = side,
                openedAt = openedAt,
                closedAt = maxOf(openedAt, closedAt),
                qty = opening.size,
                entryPrice = opening.price(),
                exitPrice = closing.price(),
                realizedPnl = gross,
                fees = fees.sumOf { it.dec(FIELD_FEE)?.abs() ?: BigDecimal.ZERO },
                // Pionex reports funding paid as negative; tradelog stores a cost as positive.
                funding = funding.sumOf { it.dec(FIELD_FUNDING_FEE) ?: BigDecimal.ZERO }.negate(),
                pnlCurrency = symbol.quote,
                volume = opening.amount + closing.amount,
                leverage = position.dec(FIELD_LEVERAGE)?.takeIf { it.signum() > 0 },
                fills = fillRecords(fills, side),
                raw = row.toString(),
                note = notes.takeIf { it.isNotEmpty() }?.joinToString(", ", prefix = "Pionex futures: "),
            ),
        )
    }

    private fun JsonNode.magnitude(field: List<String>): BigDecimal = dec(field)?.abs() ?: BigDecimal.ZERO

    /** First opening fill opens, later ones add; the last closing fill closes, earlier ones reduce. */
    private fun fillRecords(fills: List<JsonNode>, side: PositionSide): List<FillRecord> {
        val openSide = if (side == PositionSide.LONG) FillSide.BUY else FillSide.SELL
        val legs = fills.mapNotNull { fill ->
            FillRecord(
                seq = 0,
                action = FillAction.OPEN,
                side = when (fill.text(FIELD_SIDE)?.uppercase()) {
                    "BUY" -> FillSide.BUY
                    "SELL" -> FillSide.SELL
                    else -> return@mapNotNull null
                },
                ts = fill.instant(FIELD_TIMESTAMP) ?: return@mapNotNull null,
                price = fill.dec(FIELD_PRICE) ?: return@mapNotNull null,
                qty = fill.dec(FIELD_SIZE) ?: return@mapNotNull null,
                fee = fill.dec(FIELD_FEE)?.abs(),
            )
        }
        val firstOpen = legs.indexOfFirst { it.side == openSide }
        val lastClose = legs.indexOfLast { it.side != openSide }
        return legs.mapIndexed { i, leg ->
            val action = when {
                i == firstOpen -> FillAction.OPEN
                leg.side == openSide -> FillAction.ADD
                i == lastClose -> FillAction.CLOSE
                else -> FillAction.REDUCE
            }
            leg.copy(seq = i, action = action, value = leg.price * leg.qty)
        }
    }

    override fun fetchOpenPositions(credentials: ExchangeCredentials): List<OpenPositionRecord> =
        getJson(credentials, PATH_POSITIONS).rows(ROW_POSITIONS).mapNotNull(::mapOpenPosition)

    internal fun mapOpenPosition(row: JsonNode): OpenPositionRecord? {
        val symbol = normalizeSymbol(row.text(FIELD_SYMBOL) ?: return null)
        val side = sideOf(row.text(FIELD_POSITION_SIDE)) ?: return null
        val size = row.dec(FIELD_NET_SIZE)?.abs()
            ?: (row.dec(FIELD_SIZE_LONG) ?: BigDecimal.ZERO).subtract(row.dec(FIELD_SIZE_SHORT) ?: BigDecimal.ZERO).abs()
        if (size.signum() == 0) return null
        return OpenPositionRecord(
            symbol = symbol,
            side = side,
            qty = size,
            entryPrice = row.dec(FIELD_AVG_PRICE)?.takeIf { it.signum() > 0 },
            markPrice = row.dec(FIELD_MARK_PRICE)?.takeIf { it.signum() > 0 },
            unrealizedPnl = row.dec(FIELD_UNREALIZED_PNL),
            leverage = row.dec(FIELD_LEVERAGE)?.takeIf { it.signum() > 0 },
            margin = row.dec(FIELD_INITIAL_MARGIN)?.takeIf { it.signum() > 0 },
            liquidationPrice = row.dec(FIELD_LIQUIDATION_PRICE)?.takeIf { it.signum() > 0 },
            openedAt = row.instant(FIELD_CREATE_TIME),
            currency = symbol.quote,
        )
    }

    /** A position's lifetime on one symbol, the unit fills and funding are attributed to. */
    private class Span(val row: JsonNode, val symbol: String, val side: PositionSide, val isolatedMode: String?, val open: Instant, val close: Instant) {
        fun covers(ts: Instant, slack: Duration): Boolean = !ts.isBefore(open.minus(slack)) && !ts.isAfter(close.plus(slack))

        companion object {
            fun of(row: JsonNode): Span? = Span(
                row = row,
                symbol = row.text(FIELD_SYMBOL) ?: return null,
                side = sideOf(row.text(FIELD_POSITION_SIDE)) ?: return null,
                isolatedMode = row.text(FIELD_ISOLATED_MODE),
                open = row.instant(FIELD_CREATE_TIME) ?: return null,
                close = row.instant(FIELD_UPDATE_TIME) ?: return null,
            )
        }
    }

    private data class Leg(val size: BigDecimal, val amount: BigDecimal) {
        fun price(): BigDecimal? = if (size.signum() > 0) amount.divide(size, MathContext.DECIMAL64) else null
    }

    internal companion object {
        const val PATH_HISTORY_POSITIONS = "/uapi/v1/account/historyPositions"
        const val PATH_POSITIONS = "/uapi/v1/account/positions"
        const val PATH_FILLS = "/uapi/v1/trade/fills"
        const val PATH_FUNDING = "/uapi/v1/trade/fundingFee"
        const val PATH_ORDER = "/uapi/v1/trade/order"

        const val POSITION_LIMIT = 100
        const val PAGE_LIMIT = 200
        const val ID_PREFIX = "futures-"
        const val MAX_PAGES = 200

        /** Fill and position timestamps come from different records; a fill may land a moment outside. */
        val FILL_SLACK: Duration = Duration.ofSeconds(2)

        const val DOT_PERP = ".PERP"
        val PERP_SUFFIXES = listOf("_PERP", "-PERP", DOT_PERP)

        const val KEY_POSITION = "position"
        const val KEY_FILLS = "fills"
        const val KEY_FUNDING = "funding"

        val ROW_POSITIONS = listOf("data.positions")
        val ROW_FILLS = listOf("data.fills")
        val ROW_FUNDING = listOf("data.fundings")

        val FIELD_POSITION_ID = listOf("positionId")
        val FIELD_SYMBOL = listOf("symbol")
        val FIELD_POSITION_SIDE = listOf("positionSide")
        val FIELD_ISOLATED_MODE = listOf("isolatedMode")
        val FIELD_CREATE_TIME = listOf("createTime", "createdTime")
        val FIELD_UPDATE_TIME = listOf("updateTime", "updatedTime")
        val FIELD_SIZE_LONG = listOf("sizeLong")
        val FIELD_SIZE_SHORT = listOf("sizeShort")
        val FIELD_AMOUNT_LONG = listOf("amountLong")
        val FIELD_AMOUNT_SHORT = listOf("amountShort")
        val FIELD_SIZE_LIQUIDATED = listOf("sizeLiquidated")
        val FIELD_AMOUNT_LIQUIDATED = listOf("amountLiquidated")
        val FIELD_LEVERAGE = listOf("leverage")
        val FIELD_NET_SIZE = listOf("netSize")
        val FIELD_AVG_PRICE = listOf("avgPrice")
        val FIELD_MARK_PRICE = listOf("markPrice")
        val FIELD_UNREALIZED_PNL = listOf("unrealizedPnL", "unrealizedPnl")
        val FIELD_INITIAL_MARGIN = listOf("initialMargin")
        val FIELD_LIQUIDATION_PRICE = listOf("liquidationPrice")
        val FIELD_FILL_ID = listOf("id")
        val FIELD_ORDER_ID = listOf("orderId")
        val FIELD_SIDE = listOf("side")
        val FIELD_PRICE = listOf("price")
        val FIELD_SIZE = listOf("size")
        val FIELD_FEE = listOf("fee")
        val FIELD_FEE_COIN = listOf("feeCoin")
        val FIELD_TIMESTAMP = listOf("timestamp")
        val FIELD_FUNDING_FEE = listOf("fundingFee")
        val FIELD_FUNDING_COIN = listOf("fundingCoin")
        val FIELD_FUNDING_RATE = listOf("fundingRate")

        fun sideOf(raw: String?): PositionSide? = when (raw?.uppercase()) {
            "LONG" -> PositionSide.LONG
            "SHORT" -> PositionSide.SHORT
            else -> null
        }

        /** Longs pay a positive rate and shorts a negative one, so rate and fee signs name the side. */
        fun fundingSide(payment: JsonNode): PositionSide? {
            val rate = payment.dec(FIELD_FUNDING_RATE)?.signum() ?: return null
            val fee = payment.dec(FIELD_FUNDING_FEE)?.signum() ?: return null
            return when (rate * fee) {
                -1 -> PositionSide.LONG
                1 -> PositionSide.SHORT
                else -> null
            }
        }
    }
}
