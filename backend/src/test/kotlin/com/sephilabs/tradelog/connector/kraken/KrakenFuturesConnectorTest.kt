// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.kraken

import com.fasterxml.jackson.databind.ObjectMapper
import com.sephilabs.tradelog.common.errors.AppException
import com.sephilabs.tradelog.config.AppProperties
import com.sephilabs.tradelog.connector.ExchangeCredentials
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress

/** A stand-in Kraken Futures answers `/accounts` with a doc-shaped body. */
class KrakenFuturesConnectorTest {

    private val creds = ExchangeCredentials("key", "c2VjcmV0")

    private lateinit var server: HttpServer
    private var accountsAnswer = ""

    @BeforeEach
    fun startVenue() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/derivatives/api/v3/accounts") { exchange -> respond(exchange, accountsAnswer) }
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
}
