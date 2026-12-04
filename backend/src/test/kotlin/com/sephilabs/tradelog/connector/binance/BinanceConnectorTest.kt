// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.binance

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

/** A stand-in Binance answers the futures balance and position endpoints in the documented shape. */
class BinanceConnectorTest {

    private val creds = ExchangeCredentials("key", "secret")
    private lateinit var server: HttpServer
    private var balanceAnswer = "[]"
    private var positionsAnswer = "[]"
    private var symbolConfigAnswer = "[]"

    @BeforeEach
    fun startVenue() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/fapi/v3/balance") { exchange -> respond(exchange, balanceAnswer) }
        server.createContext("/fapi/v3/positionRisk") { exchange -> respond(exchange, positionsAnswer) }
        server.createContext("/fapi/v1/symbolConfig") { exchange -> respond(exchange, symbolConfigAnswer) }
        server.start()
    }

    private fun respond(exchange: HttpExchange, body: String) {
        val bytes = body.toByteArray()
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    @AfterEach
    fun stopVenue() = server.stop(0)

    private fun connector(): BinanceConnector {
        val endpoint = AppProperties.ExchangeEndpoint("http://127.0.0.1:${server.address.port}")
        return BinanceConnector(AppProperties(connectors = AppProperties.Connectors(binance = endpoint)), ObjectMapper())
    }

    private fun asset(asset: String, balance: String, crossUnPnl: String) =
        """{"accountAlias":"SgsR","asset":"$asset","balance":"$balance","crossWalletBalance":"$balance",
            "crossUnPnl":"$crossUnPnl","availableBalance":"$balance","maxWithdrawAmount":"$balance",
            "marginAvailable":true,"updateTime":1617939110373}"""

    @Test
    fun `returns the USDT and USDC wallet balance excluding unrealized pnl`() {
        balanceAnswer = "[${asset("USDT", "1200.50", "-35.10")},${asset("USDC", "100", "4")},${asset("BNB", "3", "0")}]"

        assertThat(connector().fetchBalance(creds)).isEqualByComparingTo("1300.50")
    }

    @Test
    fun `fails as unavailable when no stablecoin balance is reported`() {
        balanceAnswer = "[${asset("BNB", "3", "0")}]"

        assertThatThrownBy { connector().fetchBalance(creds) }
            .isInstanceOf(AppException::class.java)
            .hasFieldOrPropertyWithValue("code", "BALANCE_UNAVAILABLE")
    }

    private fun position(
        symbol: String,
        positionSide: String,
        amount: String,
        liquidationPrice: String = "0",
    ) = """{"symbol":"$symbol","positionSide":"$positionSide","positionAmt":"$amount","entryPrice":"2.3483",
        "breakEvenPrice":"2.349356735","markPrice":"2.39560000","unRealizedProfit":"0.23650000",
        "liquidationPrice":"$liquidationPrice","isolatedMargin":"0","notional":"11.97800000","marginAsset":"USDT",
        "isolatedWallet":"0","initialMargin":"2.39560000","maintMargin":"0.07186800",
        "positionInitialMargin":"2.39560000","openOrderInitialMargin":"0","adl":2,"bidNotional":"0",
        "askNotional":"0","updateTime":1722062678998}"""

    @Test
    fun `maps one-way positions by the sign of the amount and skips flat rows`() {
        positionsAnswer = "[${position("WLDUSDT", "BOTH", "5", "1.85")},${position("ETHUSDT", "BOTH", "-0.25")}," +
            "${position("BTCUSDT", "BOTH", "0")}]"
        symbolConfigAnswer = """[{"symbol":"WLDUSDT","marginType":"CROSSED","isAutoAddMargin":"false","leverage":5,
            "maxNotionalValue":"1000000"}]"""

        val positions = connector().fetchOpenPositions(creds)

        assertThat(positions).hasSize(2)
        val long = positions.first { it.symbol == Symbol("WLD", "USDT") }
        assertThat(long.side).isEqualTo(PositionSide.LONG)
        assertThat(long.qty).isEqualByComparingTo("5")
        assertThat(long.entryPrice).isEqualByComparingTo("2.3483")
        assertThat(long.markPrice).isEqualByComparingTo("2.3956")
        assertThat(long.unrealizedPnl).isEqualByComparingTo("0.2365")
        assertThat(long.margin).isEqualByComparingTo("2.3956")
        assertThat(long.leverage).isEqualByComparingTo("5")
        assertThat(long.liquidationPrice).isEqualByComparingTo("1.85")
        assertThat(long.currency).isEqualTo("USDT")
        val short = positions.first { it.symbol == Symbol("ETH", "USDT") }
        assertThat(short.side).isEqualTo(PositionSide.SHORT)
        assertThat(short.qty).isEqualByComparingTo("0.25")
    }

    @Test
    fun `takes the side from positionSide in hedge mode and leaves unreported fields null`() {
        positionsAnswer = "[${position("BTCUSDT", "SHORT", "-0.010")}]"

        val short = connector().fetchOpenPositions(creds).single()

        assertThat(short.side).isEqualTo(PositionSide.SHORT)
        assertThat(short.qty).isEqualByComparingTo("0.01")
        assertThat(short.liquidationPrice).isNull()
        assertThat(short.leverage).isNull()
        assertThat(short.openedAt).isNull()
    }

    @Test
    fun `returns nothing when every position is flat`() {
        positionsAnswer = "[${position("BTCUSDT", "BOTH", "0.000")}]"

        assertThat(connector().fetchOpenPositions(creds)).isEmpty()
    }
}
