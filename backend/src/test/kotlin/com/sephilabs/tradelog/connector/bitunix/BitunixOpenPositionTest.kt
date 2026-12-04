// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.bitunix

import com.fasterxml.jackson.databind.ObjectMapper
import com.sephilabs.tradelog.config.AppProperties
import com.sephilabs.tradelog.connector.ExchangeCredentials
import com.sephilabs.tradelog.connector.Symbol
import com.sephilabs.tradelog.position.PositionSide
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.time.Instant

/** A stand-in Bitunix answers the pending-positions endpoint in the documented shape. */
class BitunixOpenPositionTest {

    private val creds = ExchangeCredentials("key", "secret")

    private lateinit var server: HttpServer
    private var positions = ""

    @BeforeEach
    fun startVenue() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/futures/position/get_pending_positions") { exchange ->
            val bytes = """{"code":0,"data":[$positions],"msg":"Success"}""".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @AfterEach
    fun stopVenue() = server.stop(0)

    private fun connector(): BitunixConnector {
        val endpoint = AppProperties.ExchangeEndpoint("http://127.0.0.1:${server.address.port}")
        return BitunixConnector(AppProperties(connectors = AppProperties.Connectors(bitunix = endpoint)), ObjectMapper())
    }

    private fun position(symbol: String, side: String, qty: String, liqPrice: String = "22209") =
        """{"positionId":"12345678","symbol":"$symbol","qty":"$qty","entryValue":"30000","side":"$side",
            "positionMode":"HEDGE","marginMode":"ISOLATION","leverage":100,"fee":"0.1","funding":"-0.2",
            "realizedPNL":"102.9","margin":"300","unrealizedPNL":"1.5","liqPrice":"$liqPrice","marginRate":"0.01",
            "avgOpenPrice":"60000","ctime":1691382137448,"mtime":1691382137448}"""

    @Test
    fun `lists pending positions as long and short`() {
        positions = "${position("BTCUSDT", "LONG", "0.5")},${position("ETHUSDT", "SHORT", "2")}"

        val open = connector().fetchOpenPositions(creds)

        val long = open.first { it.side == PositionSide.LONG }
        assertThat(long.symbol).isEqualTo(Symbol("BTC", "USDT"))
        assertThat(long.qty).isEqualByComparingTo("0.5")
        assertThat(long.entryPrice).isEqualByComparingTo("60000")
        assertThat(long.unrealizedPnl).isEqualByComparingTo("1.5")
        assertThat(long.leverage).isEqualByComparingTo("100")
        assertThat(long.margin).isEqualByComparingTo("300")
        assertThat(long.liquidationPrice).isEqualByComparingTo("22209")
        assertThat(long.openedAt).isEqualTo(Instant.ofEpochMilli(1691382137448))
        assertThat(long.currency).isEqualTo("USDT")
        val short = open.first { it.side == PositionSide.SHORT }
        assertThat(short.symbol).isEqualTo(Symbol("ETH", "USDT"))
        assertThat(short.qty).isEqualByComparingTo("2")
    }

    @Test
    fun `skips zero-size rows`() {
        positions = "${position("BTCUSDT", "LONG", "0")},${position("SOLUSDT", "SHORT", "10")}"

        val open = connector().fetchOpenPositions(creds)

        assertThat(open.map { it.symbol }).containsExactly(Symbol("SOL", "USDT"))
    }

    @Test
    fun `reports the missing mark price and a zero liquidation price as null`() {
        positions = position("BTCUSDT", "LONG", "0.5", liqPrice = "0")

        val long = connector().fetchOpenPositions(creds).single()

        assertThat(long.markPrice).isNull()
        assertThat(long.liquidationPrice).isNull()
    }
}
