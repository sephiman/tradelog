// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.pionex

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.sephilabs.tradelog.config.AppProperties
import com.sephilabs.tradelog.connector.*
import com.sephilabs.tradelog.datasource.SourceKind
import com.sephilabs.tradelog.position.PositionKind
import com.sephilabs.tradelog.position.PositionSide
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.Instant

/**
 * Pionex closed trading bots, each imported as one grid run, plus hand-placed futures read by
 * [PionexFuturesConnector]. Each history keeps its own watermark, so neither hides the other.
 */
@Component
class PionexConnector(
    props: AppProperties,
    mapper: ObjectMapper,
) : PionexRestConnector(props, mapper), RunningBotConnector, OpenPositionConnector {

    override val kind = SourceKind.PIONEX

    private val futures = PionexFuturesConnector(props, mapper)

    /** Bots on the cursor's own watermark, manual futures on the `futures` stream. */
    override fun fetchClosedPositions(
        credentials: ExchangeCredentials,
        cursor: SyncCursor,
        backfillFrom: Instant?,
    ): SyncBatch {
        val bots = super.fetchClosedPositions(credentials, cursor, backfillFrom)
        val manual = futures.fetchClosedPositions(credentials, SyncCursor(lastClosedAt = cursor.streams[STREAM_FUTURES]), backfillFrom)
        val streams = manual.nextCursor.lastClosedAt?.let { cursor.streams + (STREAM_FUTURES to it) } ?: cursor.streams
        return SyncBatch(bots.records + manual.records, bots.nextCursor.copy(streams = streams))
    }

    override fun fetchOpenPositions(credentials: ExchangeCredentials): List<OpenPositionRecord> =
        futures.fetchOpenPositions(credentials)

    /** Bot payloads name perpetual bases `BTC.PERP`; the contract suffix is not part of the pair. */
    override fun normalizeSymbol(raw: String): Symbol {
        val pair = Symbols.split(raw)
        return Symbol(pair.base.removeSuffix(PERP_SUFFIX), pair.quote.removeSuffix(PERP_SUFFIX))
    }

    /** The finished-bot list has no time filter, so every page is read; the base class drops the already-held ones. */
    override fun fetchRows(creds: ExchangeCredentials, since: Instant?): List<JsonNode> = botPages(creds, STATUS_FINISHED)

    private fun botPages(creds: ExchangeCredentials, status: String): List<JsonNode> =
        pageThrough<String>(maxPages = MAX_PAGES) { token ->
            val params = sortedMapOf("status" to status)
            token?.let { params["pageToken"] = it }
            val data = getJson(creds, PATH_BOTS, params).path("data")
            Page(data.rows(ROW_RESULTS), data.text(FIELD_NEXT_PAGE))
        }

    override fun mapPosition(row: JsonNode): Mapped<PositionRecord> {
        val type = row.text(FIELD_TYPE) ?: return Mapped.Skip("no bot type")
        val gridKind = GridKind.of(type) ?: return Mapped.Skip("not a grid bot ($type)")
        val externalId = row.text(FIELD_BOT_ID) ?: return Mapped.Skip("no bot id")
        val base = row.text(FIELD_BASE) ?: return Mapped.Skip("no base")
        val quote = row.text(FIELD_QUOTE) ?: return Mapped.Skip("no quote")
        val openedAt = row.instant(FIELD_CREATE_TIME) ?: return Mapped.Skip("no create time")
        val closedAt = row.instant(FIELD_CLOSE_TIME) ?: return Mapped.Skip("no close time")
        val data = row.path("buOrderData")
        val reason = data.text(FIELD_REASON)
        if (reason in NEVER_RAN) return Mapped.Skip("bot never ran ($reason)")

        val result = when (gridKind) {
            GridKind.FUTURES -> futuresResult(data)
            GridKind.HEDGE -> hedgeResult(data)
            GridKind.SPOT -> spotResult(data)
        } ?: return Mapped.Skip("no profit figure for ${gridKind.label}")

        val trend = data.text(FIELD_TREND)?.lowercase()
        return Mapped.Ok(
            PositionRecord(
                externalId = externalId,
                symbol = normalizeSymbol("$base/$quote"),
                // A neutral grid holds no single direction; LONG keeps it in the journal, and the note says so.
                side = if (trend == TREND_SHORT) PositionSide.SHORT else PositionSide.LONG,
                openedAt = openedAt,
                closedAt = maxOf(openedAt, closedAt),
                kind = PositionKind.GRID_BOT,
                // Pionex shows the bot's profit net of costs; adding them back makes net derive to it.
                realizedPnl = result.net.add(result.fees).add(result.funding),
                fees = result.fees,
                funding = result.funding,
                pnlCurrency = quote.uppercase().removeSuffix(PERP_SUFFIX),
                volume = result.volume,
                leverage = result.leverage,
                investment = result.investment,
                raw = row.toString(),
                note = noteOf(gridKind, trend, reason, result.volumeEstimated),
            ),
        )
    }

    /** Isolated futures grid: no profit field, so the result is what came back plus what was withdrawn, less what went in. */
    private fun futuresResult(data: JsonNode): GridResult? {
        val returned = data.dec(FIELD_UNLOCK_QUOTE) ?: data.dec(FIELD_UNLOCK_USDT) ?: return null
        val invested = data.dec(FIELD_QUOTE_INVESTMENT) ?: return null
        val extraMargin = data.dec(FIELD_EXTRA_MARGIN) ?: BigDecimal.ZERO
        val withdrawn = data.dec(FIELD_PROFIT_WITHDRAWN) ?: BigDecimal.ZERO
        return GridResult(
            net = returned + withdrawn - invested - extraMargin,
            fees = BigDecimal.ZERO,
            funding = fundingCost(data.dec(FIELD_FUNDING_PAYMENT)),
            volume = null,
            leverage = data.dec(FIELD_LEVERAGE),
            investment = invested + extraMargin,
        )
    }

    private fun hedgeResult(data: JsonNode): GridResult? {
        val net = data.dec(FIELD_TOTAL_REALIZED) ?: return null
        return GridResult(
            net = net,
            fees = (data.dec(FIELD_TOTAL_FEE) ?: BigDecimal.ZERO).abs(),
            funding = fundingCost(data.dec(FIELD_TOTAL_FUNDING)),
            volume = data.dec(FIELD_TOTAL_VOLUME),
            leverage = data.path("long").dec(FIELD_LEVERAGE) ?: data.path("short").dec(FIELD_LEVERAGE),
            investment = data.dec(FIELD_INIT_QUOTE_INVESTMENT),
        )
    }

    /** Pionex zeroes `realizedProfit` on close, so the result is what came back (base at the close price) less what went in. */
    private fun spotResult(data: JsonNode): GridResult? {
        val returnedQuote = data.dec(FIELD_UNLOCK_QUOTE) ?: data.dec(FIELD_UNLOCK_USDT) ?: data.dec(FIELD_QUOTE_TOTAL_AMOUNT) ?: return null
        val invested = data.dec(FIELD_SPOT_INVESTMENT) ?: return null
        val closePrice = data.dec(FIELD_CLOSED_PRICE) ?: BigDecimal.ZERO
        val leftoverBase = data.dec(FIELD_BASE_TOTAL_AMOUNT) ?: BigDecimal.ZERO
        val withdrawn = data.dec(FIELD_PROFIT_WITHDRAWN) ?: BigDecimal.ZERO
        val baseFee = (data.dec(FIELD_FEE_IN_BASE) ?: BigDecimal.ZERO).abs()
        val quoteFees = listOf(FIELD_CLOSED_FEE, FIELD_FEE_IN_QUOTE).sumOf { (data.dec(it) ?: BigDecimal.ZERO).abs() }
        val volume = estimatedSpotVolume(data, closePrice)
        return GridResult(
            net = returnedQuote + leftoverBase * closePrice + withdrawn - invested,
            fees = quoteFees + baseFee * closePrice,
            funding = BigDecimal.ZERO,
            volume = volume,
            leverage = null,
            investment = invested,
            volumeEstimated = volume != null,
        )
    }

    /** Pionex reports no spot volume: each round is a buy and a sale of `perVolume`, valued at the grid's average level. */
    private fun estimatedSpotVolume(data: JsonNode, closePrice: BigDecimal): BigDecimal? {
        val rounds = data.dec(FIELD_PAIRED_COUNT) ?: return null
        val perOrder = data.dec(FIELD_PER_VOLUME) ?: return null
        val levelPrice = data.dec(FIELD_GRID_AVERAGE_PRICE) ?: return null
        val openingBuy = data.dec(FIELD_OPEN_QUOTE_AMOUNT) ?: BigDecimal.ZERO
        val closingSale = (data.dec(FIELD_BASE_SOLD) ?: BigDecimal.ZERO) * closePrice + (data.dec(FIELD_QUOTE_SOLD) ?: BigDecimal.ZERO)
        return rounds * BigDecimal.TWO * perOrder * levelPrice + openingBuy + closingSale
    }

    /** Pionex reports funding paid as a negative number; tradelog stores a cost as positive. */
    private fun fundingCost(pionex: BigDecimal?): BigDecimal = pionex?.negate() ?: BigDecimal.ZERO

    private fun noteOf(kind: GridKind, trend: String?, reason: String?, volumeEstimated: Boolean): String {
        val direction = when {
            kind == GridKind.HEDGE -> "long + short"
            trend == TREND_NEUTRAL -> "neutral"
            else -> null
        }
        val head = "Pionex ${kind.label}" + (direction?.let { " ($it)" } ?: "")
        val closed = reason?.let { "$head, closed by ${it.replace('_', ' ')}" } ?: head
        return if (volumeEstimated) "$closed; volume estimated from grid rounds" else closed
    }

    override fun fetchRunningBots(credentials: ExchangeCredentials): List<RunningBotRecord> {
        val rows = botPages(credentials, STATUS_RUNNING)
        val skips = SkipTally()
        val bots = mutableListOf<RunningBotRecord>()
        for (row in rows) skips.keep(row, mapRunningBot(row), bots)
        skips.report(log, venue, "(running bots)", rows.size)
        return bots
    }

    /**
     * Pionex's own running figures. A cross-margin grid reports realized profit only; a spot grid's
     * `realizedProfit` already includes its floating result; an isolated futures grid documents no
     * profit or volume at all, so those stay null unless Pionex sends one of the aggregate fields.
     */
    internal fun mapRunningBot(row: JsonNode): Mapped<RunningBotRecord> {
        val type = row.text(FIELD_TYPE) ?: return Mapped.Skip("no bot type")
        val gridKind = GridKind.of(type) ?: return Mapped.Skip("not a grid bot ($type)")
        val botId = row.text(FIELD_BOT_ID) ?: return Mapped.Skip("no bot id")
        val base = row.text(FIELD_BASE) ?: return Mapped.Skip("no base")
        val quote = row.text(FIELD_QUOTE) ?: return Mapped.Skip("no quote")
        val startedAt = row.instant(FIELD_CREATE_TIME) ?: return Mapped.Skip("no create time")
        val data = row.path("buOrderData")
        val trend = data.text(FIELD_TREND)?.lowercase()
        val investment = when (gridKind) {
            GridKind.FUTURES -> data.dec(FIELD_QUOTE_INVESTMENT)?.let { it + (data.dec(FIELD_EXTRA_MARGIN) ?: BigDecimal.ZERO) }
            GridKind.HEDGE -> data.dec(FIELD_INIT_QUOTE_INVESTMENT)
            GridKind.SPOT -> data.dec(FIELD_QUOTE_INVESTMENT)
        }
        val fees = when (gridKind) {
            GridKind.SPOT -> data.dec(FIELD_FEE_IN_QUOTE)?.abs()
            else -> data.dec(FIELD_TOTAL_FEE)?.abs()
        }
        return Mapped.Ok(
            RunningBotRecord(
                botId = botId,
                type = gridKind.botType,
                symbol = normalizeSymbol("$base/$quote"),
                direction = when {
                    gridKind == GridKind.HEDGE -> BotDirection.BOTH
                    trend == TREND_SHORT -> BotDirection.SHORT
                    trend == TREND_NEUTRAL -> BotDirection.NEUTRAL
                    else -> BotDirection.LONG
                },
                startedAt = startedAt,
                investment = investment,
                profit = data.dec(FIELD_RUNNING_PROFIT),
                gridProfit = data.dec(FIELD_GRID_PROFIT),
                volume = data.dec(FIELD_TOTAL_VOLUME),
                fees = fees,
                leverage = data.dec(FIELD_LEVERAGE) ?: data.path("long").dec(FIELD_LEVERAGE) ?: data.path("short").dec(FIELD_LEVERAGE),
                currency = quote.uppercase().removeSuffix(PERP_SUFFIX),
                name = row.text(FIELD_BOT_NAME),
            ),
        )
    }

    private enum class GridKind(val type: String, val label: String, val botType: BotType) {
        FUTURES("futures_grid", "futures grid", BotType.FUTURES_GRID),
        HEDGE("future_hedge_grid", "cross-margin futures grid", BotType.CROSS_FUTURES_GRID),
        SPOT("spot_grid", "spot grid", BotType.SPOT_GRID);

        companion object {
            fun of(type: String): GridKind? = entries.firstOrNull { it.type == type.lowercase() }
        }
    }

    /** One closed bot's money, with [net] the profit Pionex shows and costs as positive numbers. */
    private data class GridResult(
        val net: BigDecimal,
        val fees: BigDecimal,
        val funding: BigDecimal,
        val volume: BigDecimal?,
        val leverage: BigDecimal?,
        val investment: BigDecimal?,
        val volumeEstimated: Boolean = false,
    )

    internal companion object {
        const val PATH_BOTS = "/api/v1/bot/orders"
        const val MAX_PAGES = 100
        const val STREAM_FUTURES = "futures"
        const val STATUS_FINISHED = "finished"
        const val STATUS_RUNNING = "running"
        const val PERP_SUFFIX = ".PERP"
        const val TREND_SHORT = "short"
        const val TREND_NEUTRAL = "no_trend"

        /** Close reasons of a bot that failed before trading: nothing happened, so nothing to journal. */
        val NEVER_RAN = setOf("create_failed", "not_enough_balance_when_lock")

        val ROW_RESULTS = listOf("results")
        val FIELD_NEXT_PAGE = listOf("nextPageToken")
        val FIELD_TYPE = listOf("buOrderType")
        val FIELD_BOT_ID = listOf("buOrderId")
        val FIELD_BASE = listOf("base")
        val FIELD_QUOTE = listOf("quote")
        val FIELD_CREATE_TIME = listOf("createTime")
        val FIELD_CLOSE_TIME = listOf("closeTime")
        val FIELD_REASON = listOf("reasonBy")
        val FIELD_TREND = listOf("trend")
        val FIELD_LEVERAGE = listOf("leverage")
        val FIELD_QUOTE_INVESTMENT = listOf("quoteInvestment")
        val FIELD_INIT_QUOTE_INVESTMENT = listOf("initQuoteInvestment", "quoteInvestment")
        val FIELD_EXTRA_MARGIN = listOf("extraMargin")
        val FIELD_UNLOCK_QUOTE = listOf("unlockQuoteAmount")
        val FIELD_UNLOCK_USDT = listOf("unlockUsdtAmount")
        val FIELD_PROFIT_WITHDRAWN = listOf("profitWithdrawn")
        val FIELD_FUNDING_PAYMENT = listOf("fundingFeePayment")
        val FIELD_TOTAL_REALIZED = listOf("totalRealizedProfit")
        val FIELD_TOTAL_FEE = listOf("totalFee")
        val FIELD_TOTAL_FUNDING = listOf("totalFundingFee")
        val FIELD_TOTAL_VOLUME = listOf("totalVolume")
        val FIELD_FEE_IN_QUOTE = listOf("totalFeeInQuote")
        val FIELD_FEE_IN_BASE = listOf("totalFeeInBase")
        val FIELD_SPOT_INVESTMENT = listOf("quoteTotalInvestment", "quoteInvestment")
        val FIELD_QUOTE_TOTAL_AMOUNT = listOf("quoteTotalAmount")
        val FIELD_BASE_TOTAL_AMOUNT = listOf("baseTotalAmount")
        val FIELD_CLOSED_PRICE = listOf("closedPrice", "baseSellPrice")
        val FIELD_CLOSED_FEE = listOf("closedFee")
        val FIELD_PAIRED_COUNT = listOf("exchangeOrderPairedCount")
        val FIELD_PER_VOLUME = listOf("perVolume")
        val FIELD_GRID_AVERAGE_PRICE = listOf("gridAverageOpenPrice")
        val FIELD_OPEN_QUOTE_AMOUNT = listOf("openQuoteAmount")
        val FIELD_BASE_SOLD = listOf("baseAmountSell")
        val FIELD_QUOTE_SOLD = listOf("quoteAmountSell")
        val FIELD_BOT_NAME = listOf("customizeName", "botName")
        val FIELD_RUNNING_PROFIT = listOf("totalRealizedProfit", "realizedProfit")
        val FIELD_GRID_PROFIT = listOf("gridProfit")
    }
}
