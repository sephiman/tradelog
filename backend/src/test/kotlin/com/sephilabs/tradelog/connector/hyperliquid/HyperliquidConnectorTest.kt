// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.hyperliquid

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

/** A stand-in Hyperliquid answers `/info` with a clearinghouseState body shaped like the docs' example. */
class HyperliquidConnectorTest {

    private val creds = ExchangeCredentials("0x00000000000000000000000000000000000000aa", "")

    private lateinit var server: HttpServer
    private val requestBodies = mutableListOf<String>()
    private var stateAnswer = ""

    @BeforeEach
    fun startVenue() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/info") { exchange ->
            requestBodies += exchange.requestBody.readAllBytes().decodeToString()
            val bytes = stateAnswer.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @AfterEach
    fun stopVenue() = server.stop(0)

    private fun connector(): HyperliquidConnector {
        val endpoint = AppProperties.ExchangeEndpoint("http://127.0.0.1:${server.address.port}")
        return HyperliquidConnector(AppProperties(connectors = AppProperties.Connectors(hyperliquid = endpoint)), ObjectMapper())
    }

    private fun position(coin: String, unrealizedPnl: String) =
        """{"position":{"coin":"$coin","entryPx":"2986.3","leverage":{"type":"cross","value":20},"marginUsed":"4.96",
            "positionValue":"100.02","szi":"0.0335","unrealizedPnl":"$unrealizedPnl"},"type":"oneWay"}"""

    @Test
    fun `returns the account value excluding unrealized pnl of open positions`() {
        stateAnswer = """{"assetPositions":[${position("ETH", "-10.5")},${position("BTC", "4.25")}],
            "crossMarginSummary":{"accountValue":"13103.75","totalMarginUsed":"0","totalNtlPos":"0","totalRawUsd":"13103.75"},
            "marginSummary":{"accountValue":"13103.75","totalMarginUsed":"4.96","totalNtlPos":"100.02","totalRawUsd":"13003.73"},
            "time":1708622398623,"withdrawable":"13000.0"}"""

        assertThat(connector().fetchBalance(creds)).isEqualByComparingTo("13110.00")
        assertThat(requestBodies.single()).contains("\"clearinghouseState\"").contains(creds.apiKey)
    }

    @Test
    fun `fails as unavailable when the reply has no margin summary`() {
        stateAnswer = """{"assetPositions":[],"time":1708622398623}"""

        assertThatThrownBy { connector().fetchBalance(creds) }
            .isInstanceOf(AppException::class.java)
            .hasFieldOrPropertyWithValue("code", "BALANCE_UNAVAILABLE")
    }
}
