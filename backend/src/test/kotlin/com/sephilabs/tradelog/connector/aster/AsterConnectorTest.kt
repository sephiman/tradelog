// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.aster

import com.fasterxml.jackson.databind.ObjectMapper
import com.sephilabs.tradelog.common.errors.AppException
import com.sephilabs.tradelog.config.AppProperties
import com.sephilabs.tradelog.connector.ExchangeCredentials
import com.sephilabs.tradelog.connector.Symbol
import com.sephilabs.tradelog.position.PositionSide
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress

/** A stand-in Aster answers the V1 (HMAC) balance and position paths with doc-shaped arrays. */
class AsterConnectorTest {

    private val creds = ExchangeCredentials("key", "secret")

    private lateinit var server: HttpServer
    private val queries = mutableListOf<String>()
    private var rows = ""
    private var positions = ""

    @BeforeEach
    fun startVenue() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/fapi/v2/balance") { exchange ->
            queries += exchange.requestURI.rawQuery
            val bytes = "[$rows]".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.createContext("/fapi/v2/positionRisk") { exchange ->
            val bytes = "[$positions]".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @AfterEach
    fun stopVenue() = server.stop(0)

    private fun connector(): AsterConnector {
        val endpoint = AppProperties.ExchangeEndpoint("http://127.0.0.1:${server.address.port}")
        return AsterConnector(AppProperties(connectors = AppProperties.Connectors(aster = endpoint)), ObjectMapper())
    }

    private fun asset(asset: String, balance: String, crossUnPnl: String) =
        """{"accountAlias":"SgsR","asset":"$asset","balance":"$balance","crossWalletBalance":"$balance",
            "crossUnPnl":"$crossUnPnl","availableBalance":"$balance","maxWithdrawAmount":"$balance",
            "marginAvailable":true,"updateTime":1617939110373}"""

    @Test
    fun `returns the USDT and USDC wallet balance excluding unrealized pnl`() {
        rows = listOf(asset("USDT", "1200.50", "-35.2"), asset("USDC", "99.5", "3"), asset("BNB", "2", "0")).joinToString(",")

        assertThat(connector().fetchBalance(creds)).isEqualByComparingTo("1300.00")
        assertThat(queries.single()).contains("signature=").contains("timestamp=")
    }

    @Test
    fun `fails as unavailable when no stablecoin row comes back`() {
        rows = asset("BNB", "2", "0")

        assertThatThrownBy { connector().fetchBalance(creds) }
            .isInstanceOf(AppException::class.java)
            .hasFieldOrPropertyWithValue("code", "BALANCE_UNAVAILABLE")
    }

    private fun position(
        positionSide: String,
        amount: String,
        marginType: String = "isolated",
        isolatedMargin: String = "15517.54150468",
        liquidationPrice: String = "5930.78",
    ) = """{"entryPrice":"6563.66500","marginType":"$marginType","isAutoAddMargin":"false",
        "isolatedMargin":"$isolatedMargin","leverage":"10","liquidationPrice":"$liquidationPrice",
        "markPrice":"6679.50671178","maxNotionalValue":"20000000","positionAmt":"$amount","symbol":"BTCUSDT",
        "unRealizedProfit":"2316.83423560","positionSide":"$positionSide","notional":"133590.13423560",
        "isolatedWallet":"$isolatedMargin","updateTime":1625474304765}"""

    @Test
    fun `maps hedge-mode long and short positions from positionSide`() {
        positions = listOf(position("LONG", "20.000"), position("SHORT", "-10.000")).joinToString(",")

        val open = connector().fetchOpenPositions(creds)

        assertThat(open).hasSize(2)
        val long = open.first { it.side == PositionSide.LONG }
        assertThat(long.symbol).isEqualTo(Symbol("BTC", "USDT"))
        assertThat(long.qty).isEqualByComparingTo("20")
        assertThat(long.entryPrice).isEqualByComparingTo("6563.665")
        assertThat(long.markPrice).isEqualByComparingTo("6679.50671178")
        assertThat(long.unrealizedPnl).isEqualByComparingTo("2316.8342356")
        assertThat(long.leverage).isEqualByComparingTo("10")
        assertThat(long.margin).isEqualByComparingTo("15517.54150468")
        assertThat(long.liquidationPrice).isEqualByComparingTo("5930.78")
        assertThat(long.currency).isEqualTo("USDT")
        assertThat(open.first { it.side == PositionSide.SHORT }.qty).isEqualByComparingTo("10")
    }

    @Test
    fun `takes a one-way side from the amount sign and skips flat symbols`() {
        positions = listOf(position("BOTH", "-0.5"), position("BOTH", "0.000")).joinToString(",")

        val short = connector().fetchOpenPositions(creds).single()

        assertThat(short.side).isEqualTo(PositionSide.SHORT)
        assertThat(short.qty).isEqualByComparingTo("0.5")
    }

    @Test
    fun `leaves margin and liquidation price null when a cross position reports zeros`() {
        positions = position("BOTH", "1", marginType = "cross", isolatedMargin = "0", liquidationPrice = "0")

        val long = connector().fetchOpenPositions(creds).single()

        assertThat(long.side).isEqualTo(PositionSide.LONG)
        assertThat(long.margin).isNull()
        assertThat(long.liquidationPrice).isNull()
        assertThat(long.openedAt).isNull()
    }
}
