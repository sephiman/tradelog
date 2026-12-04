// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.pionex

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.sephilabs.tradelog.common.errors.AppException
import com.sephilabs.tradelog.config.AppProperties
import com.sephilabs.tradelog.connector.*
import com.sephilabs.tradelog.datasource.SourceKind
import com.sephilabs.tradelog.position.PositionKind
import com.sephilabs.tradelog.position.PositionSide
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.Instant
import java.util.SortedMap

/**
 * Pionex closed trading bots, each imported as one grid run. Hand-placed Pionex trades are not
 * read: its closed-position endpoint carries no PnL or fees.
 */
@Component
class PionexConnector(
    props: AppProperties,
    mapper: ObjectMapper,
) : ClosedPositionConnector(props.connectors.pionex, mapper, props), BalanceConnector, RunningBotConnector {

    override val kind = SourceKind.PIONEX

    /** Bot payloads name perpetual bases `BTC.PERP`; the contract suffix is not part of the pair. */
    override fun normalizeSymbol(raw: String): Symbol {
        val pair = Symbols.split(raw)
        return Symbol(pair.base.removeSuffix(PERP_SUFFIX), pair.quote.removeSuffix(PERP_SUFFIX))
    }

    // 10 requests per second per account, shared by every private endpoint.
    override val pacingMs = 150L
    override val rateLimitCodes = setOf("RATE_LIMIT", "TOO_MANY_REQUESTS")
    override val authCodes = setOf("APIKEY_LOST", "SIGNATURE_LOST", "INVALID_APIKEY", "INVALID_SIGNATURE", "APIKEY_EXPIRED")
    override val permissionCodes = setOf("PERMISSION_DENIED", "IP_NOT_WHITELISTED")

    override fun authorize(
        creds: ExchangeCredentials,
        method: String,
        path: String,
        query: SortedMap<String, String>,
    ): Auth {
        query["timestamp"] = Instant.now().toEpochMilli().toString()
        return Auth(
            headers = mapOf(
                "PIONEX-KEY" to creds.apiKey,
                "PIONEX-SIGNATURE" to ExchangeSign.hmacSha256Hex(creds.apiSecret, signingString(method, path, query)),
            ),
        )
    }

    override fun checkEnvelope(root: JsonNode, path: String) {
        if (root.path("result").asBoolean(true)) return
        failEnvelope(path, root.text(FIELD_CODE) ?: "UNKNOWN", root.path("message").asText(""))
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
                note = noteOf(gridKind, trend, reason),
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

    /** Fees charged in the base coin are valued at the bot's average cost, so the whole cost is in quote. */
    private fun spotResult(data: JsonNode): GridResult? {
        val net = data.dec(FIELD_SPOT_REALIZED) ?: return null
        val baseFee = (data.dec(FIELD_FEE_IN_BASE) ?: BigDecimal.ZERO).abs()
        val baseFeeInQuote = data.dec(FIELD_AVERAGE_COST)?.let { baseFee * it } ?: BigDecimal.ZERO
        return GridResult(
            net = net,
            fees = (data.dec(FIELD_FEE_IN_QUOTE) ?: BigDecimal.ZERO).abs() + baseFeeInQuote,
            funding = BigDecimal.ZERO,
            volume = null,
            leverage = null,
            investment = data.dec(FIELD_QUOTE_INVESTMENT),
        )
    }

    /** Pionex reports funding paid as a negative number; tradelog stores a cost as positive. */
    private fun fundingCost(pionex: BigDecimal?): BigDecimal = pionex?.negate() ?: BigDecimal.ZERO

    private fun noteOf(kind: GridKind, trend: String?, reason: String?): String {
        val direction = when {
            kind == GridKind.HEDGE -> "long + short"
            trend == TREND_NEUTRAL -> "neutral"
            else -> null
        }
        val head = "Pionex ${kind.label}" + (direction?.let { " ($it)" } ?: "")
        return reason?.let { "$head, closed by ${it.replace('_', ' ')}" } ?: head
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

    /** All of the account's Pionex holdings valued in USDT: bot account (where bots run) plus futures account. */
    override fun fetchBalance(credentials: ExchangeCredentials): BigDecimal =
        parseBalance(getJson(credentials, PATH_WALLET))

    internal fun parseBalance(root: JsonNode): BigDecimal {
        val data = root.path("data")
        data.dec(FIELD_TOTAL_USDT)?.let { return it }
        val parts = listOfNotNull(data.path("botAccount").dec(FIELD_TOTAL_USDT), data.path("traderAccount").dec(FIELD_TOTAL_USDT))
        if (parts.isEmpty()) throw AppException.badRequest("BALANCE_UNAVAILABLE", detail = "$venue wallet reports no USDT total")
        return parts.fold(BigDecimal.ZERO, BigDecimal::add)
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
    )

    internal companion object {
        /** Pionex signs `METHOD` + path + `?` + the sorted, unencoded query (timestamp included); GETs have no body. */
        fun signingString(method: String, path: String, query: Map<String, String>): String =
            method + path + "?" + query.entries.joinToString("&") { "${it.key}=${it.value}" }

        const val PATH_BOTS = "/api/v1/bot/orders"
        const val PATH_WALLET = "/api/v1/wallet/balancesFull"
        const val MAX_PAGES = 100
        const val STATUS_FINISHED = "finished"
        const val STATUS_RUNNING = "running"
        const val PERP_SUFFIX = ".PERP"
        const val TREND_SHORT = "short"
        const val TREND_NEUTRAL = "no_trend"

        /** Close reasons of a bot that failed before trading: nothing happened, so nothing to journal. */
        val NEVER_RAN = setOf("create_failed", "not_enough_balance_when_lock")

        val ROW_RESULTS = listOf("results")
        val FIELD_CODE = listOf("code")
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
        val FIELD_SPOT_REALIZED = listOf("realizedProfit")
        val FIELD_FEE_IN_QUOTE = listOf("totalFeeInQuote")
        val FIELD_FEE_IN_BASE = listOf("totalFeeInBase")
        val FIELD_AVERAGE_COST = listOf("averageCost")
        val FIELD_TOTAL_USDT = listOf("totalInUsdt")
        val FIELD_BOT_NAME = listOf("customizeName", "botName")
        val FIELD_RUNNING_PROFIT = listOf("totalRealizedProfit", "realizedProfit")
        val FIELD_GRID_PROFIT = listOf("gridProfit")
    }
}
