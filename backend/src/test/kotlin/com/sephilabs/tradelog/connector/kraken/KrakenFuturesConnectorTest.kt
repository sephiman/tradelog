// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.kraken

import com.fasterxml.jackson.databind.ObjectMapper
import com.sephilabs.tradelog.common.errors.AppException
import com.sephilabs.tradelog.config.AppProperties
import com.sephilabs.tradelog.connector.ExchangeCredentials
import com.sephilabs.tradelog.connector.Symbol
import com.sephilabs.tradelog.position.PositionSide
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.time.Instant

/** A stand-in Kraken Futures answers `/accounts`, `/openpositions` and `/tickers` with doc-shaped bodies. */
class KrakenFuturesConnectorTest {

    private val creds = ExchangeCredentials("key", "c2VjcmV0")

    private lateinit var server: HttpServer
    private var accountsAnswer = ""
    private var openPositionsAnswer = ""
    private var tickersAnswer = ""
    private var tickerCalls = 0

    @BeforeEach
    fun startVenue() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/derivatives/api/v3/accounts") { exchange -> respond(exchange, accountsAnswer) }
        server.createContext("/derivatives/api/v3/openpositions") { exchange -> respond(exchange, openPositionsAnswer) }
        server.createContext("/derivatives/api/v3/tickers") { exchange ->
            tickerCalls++
            respond(exchange, tickersAnswer)
        }
        server.start()
    }

    @AfterEach
    fun stopVenue() = server.stop(0)

    private fun respond(exchange: HttpExchange, body: String) {
        val bytes = body.toByteArray()
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun connector(): KrakenFuturesConnector {
        val endpoint = AppProperties.ExchangeEndpoint("http://127.0.0.1:${server.address.port}")
        return KrakenFuturesConnector(AppProperties(connectors = AppProperties.Connectors(kraken = endpoint)), ObjectMapper())
    }

    @Test
    fun `returns the dollar collateral of the flex wallet excluding unrealized pnl and crypto collateral`() {
        accountsAnswer = """{"result":"success","serverTime":"2026-12-03T09:45:53.818Z","accounts":{
            "cash":{"type":"cashAccount","balances":{"xbt":0.5}},
            "flex":{"type":"multiCollateralMarginAccount",
              "currencies":{
                "XBT":{"quantity":0.1185308247,"value":4998.72,"collateral":4886.49,"available":0.1185308247},
                "USD":{"quantity":5000,"value":5000,"collateral":5000,"available":5000},
                "USDT":{"quantity":1200.5,"value":1200.4,"collateral":1188.3,"available":1200.5}},
              "balanceValue":11199.12,"portfolioValue":11449.12,"collateralValue":11074.79,
              "initialMargin":300,"initialMarginWithOrders":300,"maintenanceMargin":150,
              "pnl":240,"unrealizedFunding":10,"totalUnrealized":250,"totalUnrealizedAsMargin":245,
              "marginEquity":11319.79,"availableMargin":11019.79}}}"""

        assertThat(connector().fetchBalance(creds)).isEqualByComparingTo("6200.5")
    }

    @Test
    fun `reports the balance unavailable when the reply has no flex account`() {
        accountsAnswer = """{"result":"success","serverTime":"2026-12-03T09:45:53.818Z","accounts":{}}"""

        assertThatThrownBy { connector().fetchBalance(creds) }
            .isInstanceOfSatisfying(AppException::class.java) { assertThat(it.code).isEqualTo("BALANCE_UNAVAILABLE") }
    }

    @Test
    fun `maps open linear perpetuals with the mark price from the public tickers`() {
        openPositionsAnswer = """{"result":"success","serverTime":"2026-12-03T09:45:53.818Z","openPositions":[
            {"side":"long","symbol":"PF_XBTUSD","price":95000.5,"fillTime":"2026-12-01T10:00:00.000Z","size":0.25,
             "unrealizedPnl":125.5,"unrealizedFunding":-0.42,"pnlCurrency":"USD","maxFixedLeverage":5},
            {"side":"short","symbol":"PF_ETHUSD","price":3100,"size":2,"unrealizedPnl":-30,"unrealizedFunding":null},
            {"side":"short","symbol":"PI_XBTUSD","price":9392.75,"size":10000,"unrealizedPnl":-607250.01,"unrealizedFunding":0.00001},
            {"side":"long","symbol":"PF_SOLUSD","price":150,"size":0,"unrealizedPnl":0,"unrealizedFunding":null}]}"""
        tickersAnswer = """{"result":"success","serverTime":"2026-12-03T09:45:53.818Z","tickers":[
            {"tag":"perpetual","pair":"XBT:USD","symbol":"PF_XBTUSD","markPrice":95502.5,"indexPrice":95500,"suspended":false},
            {"tag":"perpetual","pair":"ETH:USD","symbol":"PF_ETHUSD","markPrice":3115,"indexPrice":3114,"suspended":false}]}"""

        val positions = connector().fetchOpenPositions(creds)

        assertThat(positions).hasSize(2)
        val long = positions.first { it.side == PositionSide.LONG }
        assertThat(long.symbol).isEqualTo(Symbol("BTC", "USD"))
        assertThat(long.qty).isEqualByComparingTo("0.25")
        assertThat(long.entryPrice).isEqualByComparingTo("95000.5")
        assertThat(long.markPrice).isEqualByComparingTo("95502.5")
        assertThat(long.unrealizedPnl).isEqualByComparingTo("125.5")
        assertThat(long.leverage).isEqualByComparingTo("5")
        assertThat(long.openedAt).isEqualTo(Instant.parse("2026-12-01T10:00:00Z"))
        assertThat(long.currency).isEqualTo("USD")
        val short = positions.first { it.side == PositionSide.SHORT }
        assertThat(short.symbol).isEqualTo(Symbol("ETH", "USD"))
        assertThat(short.qty).isEqualByComparingTo("2")
        assertThat(short.markPrice).isEqualByComparingTo("3115")
        assertThat(short.unrealizedPnl).isEqualByComparingTo("-30")
    }

    @Test
    fun `leaves fields kraken does not report null rather than zero`() {
        openPositionsAnswer = """{"result":"success","serverTime":"2026-12-03T09:45:53.818Z","openPositions":[
            {"side":"short","symbol":"PF_ETHUSD","price":3100,"size":2,"unrealizedPnl":-30,"unrealizedFunding":null}]}"""
        tickersAnswer = """{"result":"success","serverTime":"2026-12-03T09:45:53.818Z","tickers":[]}"""

        val position = connector().fetchOpenPositions(creds).single()

        assertThat(position.markPrice).isNull()
        assertThat(position.leverage).isNull()
        assertThat(position.margin).isNull()
        assertThat(position.liquidationPrice).isNull()
        assertThat(position.openedAt).isNull()
    }

    @Test
    fun `skips the tickers call when no linear perpetual is open`() {
        openPositionsAnswer = """{"result":"success","serverTime":"2026-12-03T09:45:53.818Z","openPositions":[
            {"side":"short","symbol":"PI_XBTUSD","price":9392.75,"size":10000,"unrealizedPnl":-607250.01,"unrealizedFunding":0.00001}]}"""

        assertThat(connector().fetchOpenPositions(creds)).isEmpty()
        assertThat(tickerCalls).isZero()
    }
}
