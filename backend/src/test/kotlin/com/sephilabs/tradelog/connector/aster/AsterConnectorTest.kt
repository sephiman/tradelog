// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.aster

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

/** A stand-in Aster answers the V1 (HMAC) balance path with a doc-shaped per-asset array. */
class AsterConnectorTest {

    private val creds = ExchangeCredentials("key", "secret")

    private lateinit var server: HttpServer
    private val queries = mutableListOf<String>()
    private var rows = ""

    @BeforeEach
    fun startVenue() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/fapi/v2/balance") { exchange ->
            queries += exchange.requestURI.rawQuery
            val bytes = "[$rows]".toByteArray()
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
}
