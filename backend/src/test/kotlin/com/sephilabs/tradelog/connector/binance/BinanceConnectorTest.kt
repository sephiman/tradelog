// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.binance

import com.fasterxml.jackson.databind.ObjectMapper
import com.sephilabs.tradelog.common.errors.AppException
import com.sephilabs.tradelog.config.AppProperties
import com.sephilabs.tradelog.connector.ExchangeCredentials
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress

/** A stand-in Binance answers the futures balance endpoint in the documented shape. */
class BinanceConnectorTest {

    private val creds = ExchangeCredentials("key", "secret")
    private lateinit var server: HttpServer
    private var balanceAnswer = "[]"

    @BeforeEach
    fun startVenue() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/fapi/v3/balance") { exchange ->
            val bytes = balanceAnswer.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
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
}
