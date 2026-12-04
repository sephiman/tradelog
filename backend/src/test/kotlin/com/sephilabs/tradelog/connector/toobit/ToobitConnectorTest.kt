// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.toobit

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

/** A stand-in Toobit answers the balance, positions and exchange-info paths with doc-shaped bodies. */
class ToobitConnectorTest {

    private val creds = ExchangeCredentials("key", "secret")

    private lateinit var server: HttpServer
    private var answer = "{}"
    private var positions = "[]"

    @BeforeEach
    fun startVenue() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/futures/balance") { exchange -> respond(exchange, answer) }
        server.createContext("/api/v1/futures/positions") { exchange -> respond(exchange, positions) }
        server.createContext("/api/v1/exchangeInfo") { exchange -> respond(exchange, EXCHANGE_INFO) }
        server.start()
    }

    private fun respond(exchange: HttpExchange, body: String) {
        val bytes = body.toByteArray()
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    @AfterEach
    fun stopVenue() = server.stop(0)

    private fun connector(): ToobitConnector {
        val endpoint = AppProperties.ExchangeEndpoint("http://127.0.0.1:${server.address.port}")
        return ToobitConnector(AppProperties(connectors = AppProperties.Connectors(toobit = endpoint)), ObjectMapper())
    }

    @Test
    fun `returns the USDT wallet balance excluding unrealized pnl`() {
        answer = """[{"coin":"USDT","balance":"1520.5","availableBalance":"1399.02","positionMargin":"111.98",
            "orderMargin":"9.5","crossUnRealizedPnl":"10.01","coupon":"0"}]"""

        assertThat(connector().fetchBalance(creds)).isEqualByComparingTo("1520.5")
    }

    @Test
    fun `fails rather than reporting zero when no stablecoin row is returned`() {
        answer = "[]"

        assertThatThrownBy { connector().fetchBalance(creds) }
            .isInstanceOfSatisfying(AppException::class.java) { assertThat(it.code).isEqualTo("BALANCE_UNAVAILABLE") }
    }

    private fun position(symbol: String, side: String, contracts: String, flp: String = "12077.8") =
        """{"symbol":"$symbol","side":"$side","avgPrice":"24000","position":"$contracts","available":"$contracts",
            "leverage":"2","lastPrice":"16854.4","positionValue":"24","flp":"$flp","margin":"11.9825",
            "marginRate":"0.4992","unrealizedPnL":"-1.5","profitRate":"0","realizedPnL":"-0.018",
            "maxNotionalValue":"60000","marginType":"ISOLATED","markPrice":"16854.2"}"""

    @Test
    fun `maps open long and short positions with contracts scaled to base units`() {
        positions = "[${position("BTC-SWAP-USDT", "LONG", "10")},${position("ETH-SWAP-USDT", "SHORT", "3")}]"

        val open = connector().fetchOpenPositions(creds)

        assertThat(open).hasSize(2)
        val long = open.first { it.side == PositionSide.LONG }
        assertThat(long.symbol).isEqualTo(Symbol("BTC", "USDT"))
        assertThat(long.qty).isEqualByComparingTo("0.01")
        assertThat(long.entryPrice).isEqualByComparingTo("24000")
        assertThat(long.markPrice).isEqualByComparingTo("16854.2")
        assertThat(long.unrealizedPnl).isEqualByComparingTo("-1.5")
        assertThat(long.leverage).isEqualByComparingTo("2")
        assertThat(long.margin).isEqualByComparingTo("11.9825")
        assertThat(long.liquidationPrice).isEqualByComparingTo("12077.8")
        assertThat(long.openedAt).isNull()
        assertThat(long.currency).isEqualTo("USDT")
        val short = open.first { it.side == PositionSide.SHORT }
        assertThat(short.symbol).isEqualTo(Symbol("ETH", "USDT"))
        assertThat(short.qty).isEqualByComparingTo("0.3")
    }

    @Test
    fun `skips zero-size rows and leaves a zero liquidation price null`() {
        positions = "[${position("BTC-SWAP-USDT", "LONG", "0")},${position("ETH-SWAP-USDT", "LONG", "5", flp = "0")}]"

        val long = connector().fetchOpenPositions(creds).single()

        assertThat(long.symbol).isEqualTo(Symbol("ETH", "USDT"))
        assertThat(long.qty).isEqualByComparingTo("0.5")
        assertThat(long.liquidationPrice).isNull()
    }

    private companion object {
        const val EXCHANGE_INFO = """{"contracts":[{"symbol":"BTC-SWAP-USDT","contractMultiplier":"0.001"},
            {"symbol":"ETH-SWAP-USDT","contractMultiplier":"0.1"}]}"""
    }
}
