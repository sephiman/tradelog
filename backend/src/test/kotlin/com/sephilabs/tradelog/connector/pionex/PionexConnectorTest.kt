// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.pionex

import com.fasterxml.jackson.databind.ObjectMapper
import com.sephilabs.tradelog.common.errors.AppException
import com.sephilabs.tradelog.config.AppProperties
import com.sephilabs.tradelog.connector.BotDirection
import com.sephilabs.tradelog.connector.BotType
import com.sephilabs.tradelog.connector.ExchangeCredentials
import com.sephilabs.tradelog.connector.ExchangeSign
import com.sephilabs.tradelog.connector.PositionRecord
import com.sephilabs.tradelog.connector.Symbol
import com.sephilabs.tradelog.connector.SyncCursor
import com.sephilabs.tradelog.position.PositionKind
import com.sephilabs.tradelog.position.PositionSide
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.time.Instant

/** A stand-in Pionex that checks each request's signature and answers with spec-shaped bodies. */
class PionexConnectorTest {

    private val creds = ExchangeCredentials("key", "secret")

    private lateinit var server: HttpServer
    private val pages = mutableMapOf<String?, String>()
    private var wallet = "{}"
    private val seenTokens = mutableListOf<String?>()
    private var lastStatus: String? = null
    private val futuresBody = mutableMapOf<String, String>()
    private val futuresCalls = mutableListOf<Pair<String, Map<String, String>>>()

    @BeforeEach
    fun startVenue() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext(PionexConnector.PATH_BOTS) { exchange ->
            val query = signedQuery(exchange) ?: return@createContext respond(exchange, BAD_SIGNATURE)
            val token = query["pageToken"]
            lastStatus = query["status"]
            seenTokens += token
            respond(exchange, pages[token] ?: page(emptyList()))
        }
        // The manual-futures half of a sync: no futures trading unless a test sets some.
        server.createContext("/uapi/") { exchange ->
            signedQuery(exchange) ?: return@createContext respond(exchange, BAD_SIGNATURE)
            futuresCalls += exchange.requestURI.path to signedQuery(exchange)!!
            respond(exchange, futuresBody[exchange.requestURI.path] ?: """{"result":true,"data":{}}""")
        }
        server.createContext(PionexRestConnector.PATH_WALLET) { exchange ->
            signedQuery(exchange) ?: return@createContext respond(exchange, BAD_SIGNATURE)
            respond(exchange, wallet)
        }
        server.start()
    }

    @AfterEach
    fun stopVenue() = server.stop(0)

    /** The decoded query when the request carries the key and a valid signature, else null. */
    private fun signedQuery(exchange: HttpExchange): Map<String, String>? {
        val query = exchange.requestURI.rawQuery.orEmpty().split("&").filter { it.isNotEmpty() }.associate {
            val (k, v) = it.split("=", limit = 2)
            URLDecoder.decode(k, Charsets.UTF_8) to URLDecoder.decode(v, Charsets.UTF_8)
        }.toSortedMap()
        if (exchange.requestHeaders.getFirst("PIONEX-KEY") != "key" || "timestamp" !in query) return null
        val expected = ExchangeSign.hmacSha256Hex(
            "secret",
            PionexRestConnector.signingString(exchange.requestMethod, exchange.requestURI.path, query),
        )
        return query.takeIf { exchange.requestHeaders.getFirst("PIONEX-SIGNATURE") == expected }
    }

    private fun respond(exchange: HttpExchange, body: String) {
        val bytes = body.toByteArray()
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun connector(): PionexConnector {
        val endpoint = AppProperties.ExchangeEndpoint("http://127.0.0.1:${server.address.port}")
        return PionexConnector(AppProperties(connectors = AppProperties.Connectors(pionex = endpoint)), ObjectMapper())
    }

    private fun sync(cursor: SyncCursor = SyncCursor()): List<PositionRecord> =
        connector().fetchClosedPositions(creds, cursor, backfillFrom = null).records

    private fun net(r: PositionRecord): BigDecimal = r.realizedPnl.subtract(r.fees).subtract(r.funding)

    @Test
    fun `imports a closed cross-margin futures grid as a grid run whose net is Pionex's total profit`() {
        pages[null] = page(listOf(bot("h1", "future_hedge_grid", "BTC.PERP", """
            "initQuoteInvestment": "1000", "totalRealizedProfit": "42.5", "totalFee": "3.2",
            "totalFundingFee": "-1.3", "totalVolume": "85000", "reasonBy": "profit_stop",
            "long": { "leverage": "5" }, "short": { "leverage": "5" }
        """)))

        val run = sync().single()

        assertThat(run.externalId).isEqualTo("h1")
        assertThat(run.kind).isEqualTo(PositionKind.GRID_BOT)
        assertThat(run.symbol).isEqualTo(Symbol("BTC", "USDT"))
        assertThat(run.qty).isNull()
        assertThat(run.entryPrice).isNull()
        assertThat(run.openedAt).isEqualTo(Instant.ofEpochMilli(OPENED))
        assertThat(run.closedAt).isEqualTo(Instant.ofEpochMilli(CLOSED))
        assertThat(net(run)).isEqualByComparingTo("42.5")
        assertThat(run.fees).isEqualByComparingTo("3.2")
        assertThat(run.funding).isEqualByComparingTo("1.3")
        assertThat(run.volume).isEqualByComparingTo("85000")
        assertThat(run.leverage).isEqualByComparingTo("5")
        assertThat(run.investment).isEqualByComparingTo("1000")
        assertThat(run.note).isEqualTo("Pionex cross-margin futures grid (long + short), closed by profit stop")
    }

    @Test
    fun `derives an isolated futures grid's profit from what came back, what was withdrawn and what went in`() {
        pages[null] = page(listOf(bot("f1", "futures_grid", "ETH.PERP", """
            "trend": "short", "leverage": "3", "quoteInvestment": "500", "extraMargin": "50",
            "unlockQuoteAmount": "560", "profitWithdrawn": "15", "fundingFeePayment": "-2.5",
            "reasonBy": "user_cancel"
        """)))

        val run = sync().single()

        assertThat(run.side).isEqualTo(PositionSide.SHORT)
        assertThat(run.symbol).isEqualTo(Symbol("ETH", "USDT"))
        // 560 back + 15 withdrawn − (500 invested + 50 extra margin)
        assertThat(net(run)).isEqualByComparingTo("25")
        assertThat(run.funding).isEqualByComparingTo("2.5")
        assertThat(run.investment).isEqualByComparingTo("550")
        assertThat(run.leverage).isEqualByComparingTo("3")
    }

    @Test
    fun `records a neutral grid as long and says so in the note`() {
        pages[null] = page(listOf(bot("f2", "futures_grid", "SOL.PERP", """
            "trend": "no_trend", "quoteInvestment": "200", "unlockQuoteAmount": "190", "reasonBy": "loss_stop"
        """)))

        val run = sync().single()

        assertThat(run.side).isEqualTo(PositionSide.LONG)
        assertThat(net(run)).isEqualByComparingTo("-10")
        assertThat(run.note).isEqualTo("Pionex futures grid (neutral), closed by loss stop")
    }

    @Test
    fun `derives a closed spot grid's profit from what came back, since Pionex zeroes its realized profit on close`() {
        // Trimmed from a real cancelled BTC/USDT spot grid that Pionex shows as +3.39 on 105.52 invested.
        pages[null] = page(listOf(bot("s1", "spot_grid", "BTC", """
            "trend": "long", "quoteInvestment": "105.0895061", "quoteTotalInvestment": "105.52",
            "realizedProfit": "0", "gridProfit": "2.0579290716075", "unlockUsdtAmount": "108.8555679833145",
            "quoteTotalAmount": "108.8555679833145", "baseTotalAmount": "0.00000076615", "closedPrice": "47551.81",
            "closedFee": "0.02035217468", "totalFeeInQuote": "0", "totalFeeInBase": "0",
            "averageCost": "-4353674.846067349735691444234", "profitWithdrawn": "0", "reasonBy": "user_cancel"
        """)))

        val run = sync().single()

        // 108.8556 USDT back + 0.00000076615 BTC dust × 47551.81 − 105.52 invested
        assertThat(net(run)).isEqualByComparingTo("3.371999802546")
        assertThat(run.fees).isEqualByComparingTo("0.02035217468")
        assertThat(run.realizedPnl.setScale(2, java.math.RoundingMode.HALF_UP)).isEqualByComparingTo("3.39")
        assertThat(run.funding).isEqualByComparingTo("0")
        assertThat(run.investment).isEqualByComparingTo("105.52")
    }

    @Test
    fun `estimates a closed spot grid's volume from its rounds, opening buy and closing sale and says so`() {
        pages[null] = page(listOf(bot("s3", "spot_grid", "BTC", """
            "trend": "long", "quoteTotalInvestment": "105.52", "unlockUsdtAmount": "108.8555679833145",
            "closedPrice": "47551.81", "exchangeOrderPairedCount": 138, "perVolume": "0.000061",
            "gridAverageOpenPrice": "49244.435", "openQuoteAmount": "53.42848602", "baseAmountSell": "0.000856",
            "quoteAmountSell": "0", "reasonBy": "user_cancel"
        """)))

        val run = sync().single()

        // 138 rounds × 2 orders × 0.000061 BTC × 49244.435 + 53.43 opening buy + 0.000856 BTC × 47551.81 closing sale
        assertThat(run.volume).isEqualByComparingTo("923.21214304")
        assertThat(run.note).isEqualTo("Pionex spot grid, closed by user cancel; volume estimated from grid rounds")
    }

    @Test
    fun `values a spot grid's base-coin fees at its close price`() {
        pages[null] = page(listOf(bot("s2", "spot_grid", "BTC", """
            "trend": "long", "quoteTotalInvestment": "300", "unlockQuoteAmount": "312", "closedPrice": "60000",
            "totalFeeInQuote": "0.4", "totalFeeInBase": "0.00001", "closedFee": "0.1"
        """)))

        val run = sync().single()

        assertThat(net(run)).isEqualByComparingTo("12")
        assertThat(run.fees).isEqualByComparingTo("1.1") // 0.1 closing + 0.4 + 0.00001 × 60000
        assertThat(run.volume).isNull()
        assertThat(run.note).isEqualTo("Pionex spot grid")
    }

    @Test
    fun `skips copy-trading bots and bots that failed before trading`() {
        pages[null] = page(listOf(
            bot("c1", "smart_copy", "BTC", """ "realizedProfit": "5" """),
            bot("x1", "futures_grid", "BTC.PERP", """ "reasonBy": "create_failed", "quoteInvestment": "100" """),
            bot("f3", "futures_grid", "BTC.PERP", """ "quoteInvestment": "100", "unlockQuoteAmount": "101" """),
        ))

        assertThat(sync().map { it.externalId }).containsExactly("f3")
    }

    @Test
    fun `follows page tokens until Pionex returns none`() {
        pages[null] = page(listOf(bot("a", "futures_grid", "BTC.PERP", ISOLATED_BODY)), next = "p2")
        pages["p2"] = page(listOf(bot("b", "futures_grid", "BTC.PERP", ISOLATED_BODY)))

        assertThat(sync().map { it.externalId }).containsExactly("a", "b")
        assertThat(seenTokens).containsExactly(null, "p2")
    }

    @Test
    fun `returns only bots closed after the sync watermark`() {
        pages[null] = page(listOf(
            bot("old", "futures_grid", "BTC.PERP", ISOLATED_BODY, closed = CLOSED - 1000),
            bot("new", "futures_grid", "BTC.PERP", ISOLATED_BODY, closed = CLOSED + 1000),
        ))

        val records = sync(SyncCursor(lastClosedAt = Instant.ofEpochMilli(CLOSED)))

        assertThat(records.map { it.externalId }).containsExactly("new")
    }

    @Test
    fun `reports a rejected key as invalid credentials`() {
        pages[null] = """{"result": false, "code": "INVALID_APIKEY", "message": "Invalid API Key", "timestamp": 1}"""

        assertThatThrownBy { sync() }
            .isInstanceOfSatisfying(AppException::class.java) { assertThat(it.code).isEqualTo("DATA_SOURCE_CREDENTIALS_INVALID") }
    }

    @Test
    fun `reads running bots with only the figures Pionex reports for each type`() {
        pages[null] = page(listOf(
            bot("s9", "spot_grid", "BTC", """
                "trend": "long", "quoteInvestment": "300", "realizedProfit": "12", "gridProfit": "9",
                "totalFeeInQuote": "0.4"
            """),
            bot("f9", "futures_grid", "ETH.PERP", """ "trend": "short", "leverage": "4", "quoteInvestment": "100", "extraMargin": "20" """),
        ))

        val bots = connector().fetchRunningBots(creds)

        assertThat(bots.map { it.botId }).containsExactly("s9", "f9")
        val spot = bots[0]
        assertThat(spot.type).isEqualTo(BotType.SPOT_GRID)
        assertThat(spot.direction).isEqualTo(BotDirection.LONG)
        assertThat(spot.profit).isEqualByComparingTo("12")
        assertThat(spot.gridProfit).isEqualByComparingTo("9")
        assertThat(spot.fees).isEqualByComparingTo("0.4")
        assertThat(spot.volume).isNull()
        val futures = bots[1]
        assertThat(futures.direction).isEqualTo(BotDirection.SHORT)
        assertThat(futures.investment).isEqualByComparingTo("120")
        assertThat(futures.leverage).isEqualByComparingTo("4")
        assertThat(futures.profit).isNull()
        assertThat(futures.startedAt).isEqualTo(Instant.ofEpochMilli(OPENED))
        assertThat(lastStatus).isEqualTo("running")
    }

    @Test
    fun `balance is the whole wallet valued in USDT, bots included`() {
        wallet = """{"result": true, "data": {"totalInUsdt": "12345.67", "totalInBtc": "0.18",
            "botAccount": {"totalInUsdt": "8000.00", "detail": []},
            "traderAccount": {"totalInUsdt": "4345.67", "detail": []}}, "timestamp": 1}"""

        assertThat(connector().fetchBalance(creds)).isEqualByComparingTo("12345.67")
    }

    @Test
    fun `balance adds the bot and futures accounts when the wallet total is missing`() {
        wallet = """{"result": true, "data": {"botAccount": {"totalInUsdt": "800"}, "traderAccount": {"totalInUsdt": "200.5"}}}"""

        assertThat(connector().fetchBalance(creds)).isEqualByComparingTo("1000.5")
    }

    @Test
    fun `fails rather than reporting zero when the wallet has no USDT total`() {
        wallet = """{"result": true, "data": {}}"""

        assertThatThrownBy { connector().fetchBalance(creds) }
            .isInstanceOfSatisfying(AppException::class.java) { assertThat(it.code).isEqualTo("BALANCE_UNAVAILABLE") }
    }

    private fun manualPosition(id: String, close: Long) =
        """{"result":true,"data":{"positions":[{"positionId":"$id","symbol":"BTC_USDT_PERP","positionSide":"LONG",
            "sizeLong":"1","amountLong":"60000","sizeShort":"1","amountShort":"60500","createTime":${close - 3_600_000},
            "updateTime":$close}]}}"""

    @Test
    fun `one sync brings bots and manual futures, each on its own watermark`() {
        pages[null] = page(listOf(bot("h1", "future_hedge_grid", "BTC.PERP", """ "totalRealizedProfit": "10" """)))
        futuresBody[PionexFuturesConnector.PATH_HISTORY_POSITIONS] = manualPosition("m1", MANUAL_CLOSED)

        val batch = connector().fetchClosedPositions(creds, SyncCursor(), backfillFrom = null)

        assertThat(batch.records.map { it.externalId }).containsExactlyInAnyOrder("h1", "futures-m1")
        assertThat(batch.records.single { it.externalId == "futures-m1" }.realizedPnl).isEqualByComparingTo("500")
        assertThat(batch.nextCursor.lastClosedAt).isEqualTo(Instant.ofEpochMilli(CLOSED))
        assertThat(batch.nextCursor.streams).containsEntry(PionexConnector.STREAM_FUTURES, Instant.ofEpochMilli(MANUAL_CLOSED))
    }

    @Test
    fun `a recent bot watermark does not hide manual history never imported`() {
        futuresBody[PionexFuturesConnector.PATH_HISTORY_POSITIONS] = manualPosition("old", MANUAL_CLOSED)

        val batch = connector().fetchClosedPositions(creds, SyncCursor(lastClosedAt = Instant.ofEpochMilli(CLOSED)), backfillFrom = null)

        assertThat(batch.records.map { it.externalId }).containsExactly("futures-old")
        assertThat(futuresCalls.first { it.first == PionexFuturesConnector.PATH_HISTORY_POSITIONS }.second).doesNotContainKey("startTime")
        assertThat(batch.nextCursor.lastClosedAt).isEqualTo(Instant.ofEpochMilli(CLOSED))
    }

    @Test
    fun `manual futures resume from their own watermark and keep it when nothing new closed`() {
        val mark = Instant.ofEpochMilli(MANUAL_CLOSED)
        futuresBody[PionexFuturesConnector.PATH_HISTORY_POSITIONS] = manualPosition("seen", MANUAL_CLOSED)

        val batch = connector().fetchClosedPositions(
            creds, SyncCursor(streams = mapOf(PionexConnector.STREAM_FUTURES to mark)), backfillFrom = null,
        )

        assertThat(batch.records).isEmpty()
        val start = futuresCalls.first { it.first == PionexFuturesConnector.PATH_HISTORY_POSITIONS }.second.getValue("startTime")
        assertThat(Instant.ofEpochMilli(start.toLong())).isEqualTo(mark.minus(java.time.Duration.ofDays(30)))
        assertThat(batch.nextCursor.streams).containsEntry(PionexConnector.STREAM_FUTURES, mark)
    }

    @Test
    fun `reads open futures positions`() {
        futuresBody[PionexFuturesConnector.PATH_POSITIONS] = """{"result":true,"data":{"positions":[{"symbol":"ETH_USDT_PERP",
            "positionSide":"LONG","netSize":"2","avgPrice":"3000","unrealizedPnL":"40","leverage":"5"}]}}"""

        val open = connector().fetchOpenPositions(creds).single()

        assertThat(open.symbol).isEqualTo(Symbol("ETH", "USDT"))
        assertThat(open.unrealizedPnl).isEqualByComparingTo("40")
    }

    private fun page(bots: List<String>, next: String? = null): String =
        """{"result": true, "data": {"results": [${bots.joinToString(",")}],
            "nextPageToken": ${next?.let { "\"$it\"" } ?: "null"}}, "timestamp": 1}"""

    private fun bot(id: String, type: String, base: String, data: String, closed: Long = CLOSED): String =
        """{"buOrderType": "$type", "buOrderId": "$id", "exchange": "pionex.v2", "base": "$base",
            "quote": "USDT", "status": "canceled", "createTime": $OPENED, "closeTime": $closed,
            "buOrderData": { $data }}"""

    private companion object {
        const val OPENED = 1_760_000_000_000L
        const val CLOSED = 1_760_500_000_000L
        const val MANUAL_CLOSED = 1_740_000_000_000L
        const val ISOLATED_BODY = """ "quoteInvestment": "100", "unlockQuoteAmount": "105" """
        const val BAD_SIGNATURE = """{"result": false, "code": "INVALID_SIGNATURE", "message": "Invalid signature"}"""
    }
}
