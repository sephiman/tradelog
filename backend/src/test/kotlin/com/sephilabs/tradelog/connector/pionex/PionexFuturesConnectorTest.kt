// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.pionex

import com.fasterxml.jackson.databind.ObjectMapper
import com.sephilabs.tradelog.config.AppProperties
import com.sephilabs.tradelog.connector.ExchangeCredentials
import com.sephilabs.tradelog.connector.ExchangeSign
import com.sephilabs.tradelog.connector.PositionRecord
import com.sephilabs.tradelog.connector.Symbol
import com.sephilabs.tradelog.connector.SyncCursor
import com.sephilabs.tradelog.position.FillAction
import com.sephilabs.tradelog.position.PositionSide
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.URLDecoder

/** A stand-in Pionex futures API that checks every signature and serves spec-shaped bodies. */
class PionexFuturesConnectorTest {

    private val creds = ExchangeCredentials("key", "secret")
    private lateinit var server: HttpServer

    private var positions = listOf<String>()
    private var openPositions = listOf<String>()
    private var funding = listOf<String>()

    /** Fills by symbol; each answer is the newest [PAGE] at or before the request's endTime. */
    private val fills = mutableMapOf<String, List<String>>()
    private val orders = mutableMapOf<String, String>()
    private val fillRequests = mutableListOf<Map<String, String>>()
    private val orderRequests = mutableListOf<String>()

    @BeforeEach
    fun startVenue() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext(PionexFuturesConnector.PATH_HISTORY_POSITIONS) { ex ->
            signed(ex) ?: return@createContext respond(ex, BAD_SIGNATURE)
            respond(ex, data("positions", positions))
        }
        server.createContext(PionexFuturesConnector.PATH_POSITIONS) { ex ->
            signed(ex) ?: return@createContext respond(ex, BAD_SIGNATURE)
            respond(ex, data("positions", openPositions))
        }
        server.createContext(PionexFuturesConnector.PATH_FUNDING) { ex ->
            signed(ex) ?: return@createContext respond(ex, BAD_SIGNATURE)
            respond(ex, data("fundings", funding))
        }
        server.createContext(PionexFuturesConnector.PATH_FILLS) { ex ->
            val query = signed(ex) ?: return@createContext respond(ex, BAD_SIGNATURE)
            fillRequests += query
            val end = query["endTime"]?.toLong() ?: Long.MAX_VALUE
            val rows = fills[query["symbol"]].orEmpty()
                .filter { ObjectMapper().readTree(it).path("timestamp").asLong() <= end }
                .sortedByDescending { ObjectMapper().readTree(it).path("timestamp").asLong() }
                .take(query.getValue("limit").toInt())
            respond(ex, data("fills", rows))
        }
        server.createContext(PionexFuturesConnector.PATH_ORDER) { ex ->
            val query = signed(ex) ?: return@createContext respond(ex, BAD_SIGNATURE)
            orderRequests += query.getValue("orderId")
            respond(ex, """{"result":true,"data":${orders[query["orderId"]] ?: "{}"}}""")
        }
        server.start()
    }

    @AfterEach
    fun stopVenue() = server.stop(0)

    private fun signed(ex: HttpExchange): Map<String, String>? {
        val query = ex.requestURI.rawQuery.orEmpty().split("&").filter { it.isNotEmpty() }.associate {
            val (k, v) = it.split("=", limit = 2)
            URLDecoder.decode(k, Charsets.UTF_8) to URLDecoder.decode(v, Charsets.UTF_8)
        }.toSortedMap()
        if (ex.requestHeaders.getFirst("PIONEX-KEY") != "key" || "timestamp" !in query) return null
        val expected = ExchangeSign.hmacSha256Hex("secret", PionexRestConnector.signingString(ex.requestMethod, ex.requestURI.path, query))
        return query.takeIf { ex.requestHeaders.getFirst("PIONEX-SIGNATURE") == expected }
    }

    private fun respond(ex: HttpExchange, body: String) {
        val bytes = body.toByteArray()
        ex.sendResponseHeaders(200, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun data(key: String, rows: List<String>) = """{"result":true,"data":{"$key":[${rows.joinToString(",")}]}}"""

    private fun connector(): PionexFuturesConnector {
        val endpoint = AppProperties.ExchangeEndpoint("http://127.0.0.1:${server.address.port}")
        return PionexFuturesConnector(AppProperties(connectors = AppProperties.Connectors(pionex = endpoint)), ObjectMapper())
    }

    private fun sync(): List<PositionRecord> = connector().fetchClosedPositions(creds, SyncCursor(), backfillFrom = null).records

    private fun position(
        id: String, symbol: String, side: String, open: Long, close: Long,
        sizeLong: String, amountLong: String, sizeShort: String, amountShort: String, extra: String = "",
    ) = """{"positionId":"$id","symbol":"$symbol","isolatedMode":"CROSS","positionSide":"$side",
        "sizeLong":"$sizeLong","amountLong":"$amountLong","sizeShort":"$sizeShort","amountShort":"$amountShort",
        "amountSettled":"0","leverage":"10","createTime":$open,"updateTime":$close$extra}"""

    private fun fill(id: String, symbol: String, side: String, ts: Long, price: String, size: String, fee: String, orderId: String = "o$id", coin: String = "USDT") =
        """{"id":"$id","orderId":"$orderId","symbol":"$symbol","side":"$side","role":"TAKER","price":"$price","size":"$size",
        "fee":"$fee","feeCoin":"$coin","feeType":"TRADING","timestamp":$ts}"""

    private fun funding(symbol: String, ts: Long, fee: String, rate: String) =
        """{"symbol":"$symbol","isolatedMode":"CROSS","fundingFee":"$fee","fundingCoin":"USDT","timestamp":$ts,"fundingRate":"$rate"}"""

    @Test
    fun `derives a closed long's PnL from its amounts and sums its fees and funding`() {
        positions = listOf(position("p1", "BTC_USDT_PERP", "LONG", T0, T0 + HOUR, "0.2", "12000", "0.2", "12400"))
        fills["BTC_USDT_PERP"] = listOf(
            fill("f1", "BTC_USDT_PERP", "BUY", T0, "60000", "0.1", "3"),
            fill("f2", "BTC_USDT_PERP", "BUY", T0 + 1000, "60000", "0.1", "3"),
            fill("f3", "BTC_USDT_PERP", "SELL", T0 + HOUR, "62000", "0.2", "6.2"),
            fill("x", "BTC_USDT_PERP", "SELL", T0 - DAY, "50000", "1", "99"),
        )
        funding = listOf(funding("BTC_USDT_PERP", T0 + 1800_000, "-1.5", "0.0001"), funding("BTC_USDT_PERP", T0 - DAY, "-50", "0.0001"))

        val p = sync().single()

        assertThat(p.externalId).isEqualTo("futures-p1")
        assertThat(p.symbol).isEqualTo(Symbol("BTC", "USDT"))
        assertThat(p.side).isEqualTo(PositionSide.LONG)
        assertThat(p.qty).isEqualByComparingTo("0.2")
        assertThat(p.entryPrice).isEqualByComparingTo("60000")
        assertThat(p.exitPrice).isEqualByComparingTo("62000")
        assertThat(p.realizedPnl).isEqualByComparingTo("400")
        assertThat(p.fees).isEqualByComparingTo("12.2")
        assertThat(p.funding).isEqualByComparingTo("1.5")
        assertThat(p.volume).isEqualByComparingTo("24400")
        assertThat(p.leverage).isEqualByComparingTo("10")
        assertThat(p.fills.map { it.action }).containsExactly(FillAction.OPEN, FillAction.ADD, FillAction.CLOSE)
        assertThat(p.note).isNull()
    }

    @Test
    fun `reads Pionex's signed cash-flow amounts by magnitude`() {
        // The real shape: long cost and short size come negative.
        positions = listOf(position("live", "SOL_USDT_PERP", "LONG", T0, T0 + HOUR, "9.88", "-599.18", "-9.88", "602.19"))

        val p = sync().single()

        assertThat(p.realizedPnl).isEqualByComparingTo("3.01")
        assertThat(p.entryPrice!!.toDouble()).isCloseTo(60.6457, org.assertj.core.data.Offset.offset(0.001))
        assertThat(p.exitPrice!!.toDouble()).isCloseTo(60.9504, org.assertj.core.data.Offset.offset(0.001))
        assertThat(p.volume).isEqualByComparingTo("1201.37")
        assertThat(p.note).isNull()
    }

    @Test
    fun `a short profits when it buys back below its sale`() {
        positions = listOf(position("s1", "ETH_USDT_PERP", "SHORT", T0, T0 + HOUR, "2", "6000", "2", "6400"))

        val p = sync().single()

        assertThat(p.realizedPnl).isEqualByComparingTo("400")
        assertThat(p.entryPrice).isEqualByComparingTo("3200")
        assertThat(p.exitPrice).isEqualByComparingTo("3000")
        assertThat(p.funding).isEqualByComparingTo("0")
    }

    @Test
    fun `hedge-mode fills and funding go to the right side of two overlapping positions`() {
        positions = listOf(
            position("L", "BTC_USDT_PERP", "LONG", T0, T0 + DAY, "1", "60000", "1", "61000"),
            position("S", "BTC_USDT_PERP", "SHORT", T0, T0 + DAY, "1", "60000", "1", "61000"),
        )
        fills["BTC_USDT_PERP"] = listOf(
            fill("a", "BTC_USDT_PERP", "BUY", T0 + HOUR, "60000", "1", "5", orderId = "long-open"),
            fill("b", "BTC_USDT_PERP", "SELL", T0 + HOUR, "60000", "1", "7", orderId = "short-open"),
        )
        orders["long-open"] = """{"orderId":"long-open","positionSide":"LONG"}"""
        orders["short-open"] = """{"orderId":"short-open","positionSide":"SHORT"}"""
        // Positive rate: the long pays (negative fee), the short receives.
        funding = listOf(funding("BTC_USDT_PERP", T0 + 2 * HOUR, "-2", "0.0001"), funding("BTC_USDT_PERP", T0 + 2 * HOUR, "1.8", "0.0001"))

        val byId = sync().associateBy { it.externalId.removePrefix("futures-") }

        assertThat(byId.getValue("L").fees).isEqualByComparingTo("5")
        assertThat(byId.getValue("S").fees).isEqualByComparingTo("7")
        assertThat(byId.getValue("L").funding).isEqualByComparingTo("2")
        assertThat(byId.getValue("S").funding).isEqualByComparingTo("-1.8")
        assertThat(orderRequests).containsExactlyInAnyOrder("long-open", "short-open")
    }

    @Test
    fun `a liquidation reported beside the closing leg completes it`() {
        positions = listOf(
            position("liq", "SOL_USDT_PERP", "LONG", T0, T0 + HOUR, "10", "1500", "0", "0",
                extra = ""","sizeLiquidated":"10","amountLiquidated":"1350""""),
        )

        val p = sync().single()

        assertThat(p.realizedPnl).isEqualByComparingTo("-150")
        assertThat(p.exitPrice).isEqualByComparingTo("135")
        assertThat(p.note).isEqualTo("Pionex futures: liquidated")
    }

    @Test
    fun `pages back through fills when a page is full`() {
        positions = listOf(position("p", "BTC_USDT_PERP", "LONG", T0, T0 + DAY, "1", "60000", "1", "60000"))
        fills["BTC_USDT_PERP"] = (0 until PAGE + 5).map { i -> fill("f$i", "BTC_USDT_PERP", "BUY", T0 + 1000L * (i + 1), "1", "1", "1") }

        val p = sync().single()

        assertThat(p.fees).isEqualByComparingTo((PAGE + 5).toString())
        assertThat(fillRequests).hasSize(2)
    }

    @Test
    fun `leaves out fees charged in another coin and says so`() {
        positions = listOf(position("p", "BTC_USDT_PERP", "LONG", T0, T0 + HOUR, "1", "60000", "1", "60000"))
        fills["BTC_USDT_PERP"] = listOf(
            fill("a", "BTC_USDT_PERP", "BUY", T0, "60000", "1", "4"),
            fill("b", "BTC_USDT_PERP", "SELL", T0 + HOUR, "60000", "1", "0.5", coin = "PI"),
        )

        val p = sync().single()

        assertThat(p.fees).isEqualByComparingTo("4")
        assertThat(p.note).contains("not in USDT")
    }

    @Test
    fun `maps open positions with Pionex's own unrealized PnL`() {
        openPositions = listOf(
            """{"positionId":"o1","symbol":"BTC_USDT_PERP","isolatedMode":"ISOLATED","positionSide":"SHORT","netSize":"-0.5",
            "avgPrice":"64000","unrealizedPnL":"-120.5","markPrice":"64241","initialMargin":"3200","liquidationPrice":"70000",
            "leverage":"10","createTime":$T0}""",
            """{"positionId":"o2","symbol":"ETH_USDT_PERP","positionSide":"LONG","netSize":"0"}""",
        )

        val open = connector().fetchOpenPositions(creds).single()

        assertThat(open.symbol).isEqualTo(Symbol("BTC", "USDT"))
        assertThat(open.side).isEqualTo(PositionSide.SHORT)
        assertThat(open.qty).isEqualByComparingTo("0.5")
        assertThat(open.entryPrice).isEqualByComparingTo("64000")
        assertThat(open.unrealizedPnl).isEqualByComparingTo("-120.5")
        assertThat(open.margin).isEqualByComparingTo("3200")
        assertThat(open.liquidationPrice).isEqualByComparingTo("70000")
        assertThat(open.currency).isEqualTo("USDT")
    }

    @Test
    fun `normalizes the perpetual suffix away`() {
        val c = connector()
        assertThat(c.normalizeSymbol("BTC_USDT_PERP")).isEqualTo(Symbol("BTC", "USDT"))
        assertThat(c.normalizeSymbol("ETH.PERP_USDT")).isEqualTo(Symbol("ETH", "USDT"))
    }

    private companion object {
        const val T0 = 1_760_000_000_000L
        const val HOUR = 3_600_000L
        const val DAY = 24 * HOUR
        const val PAGE = PionexFuturesConnector.PAGE_LIMIT
        const val BAD_SIGNATURE = """{"result":false,"code":"INVALID_SIGNATURE","message":"bad signature"}"""
    }
}
