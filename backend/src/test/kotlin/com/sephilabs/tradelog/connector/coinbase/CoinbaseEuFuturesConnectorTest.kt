// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.coinbase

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

/** A stand-in Advanced Trade API answers the CFM balance summary with a doc-shaped body. */
class CoinbaseEuFuturesConnectorTest {

    private val creds = ExchangeCredentials("organizations/org/apiKeys/key", "GqgizGEd42bKhI4h3fIQhfO0Qp/HSTROpyO/HiuoY0I=")

    private lateinit var server: HttpServer
    private var balanceAnswer = ""

    @BeforeEach
    fun startVenue() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v3/brokerage/cfm/balance_summary") { exchange -> respond(exchange, balanceAnswer) }
        server.start()
    }

    @AfterEach
    fun stopVenue() = server.stop(0)

    private fun respond(exchange: HttpExchange, body: String) {
        val bytes = body.toByteArray()
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun connector(): CoinbaseEuFuturesConnector {
        val endpoint = AppProperties.ExchangeEndpoint("http://127.0.0.1:${server.address.port}")
        return CoinbaseEuFuturesConnector(AppProperties(connectors = AppProperties.Connectors(coinbaseEu = endpoint)), ObjectMapper())
    }

    @Test
    fun `returns the futures account cash balance excluding unrealized pnl`() {
        balanceAnswer = """{"balance_summary":{
            "futures_buying_power":{"value":"1500.00","currency":"USD"},
            "total_usd_balance":{"value":"3000.00","currency":"USD"},
            "cbi_usd_balance":{"value":"2000.00","currency":"USD"},
            "cfm_usd_balance":{"value":"1000.00","currency":"USD"},
            "total_open_orders_hold_amount":{"value":"300.00","currency":"USD"},
            "unrealized_pnl":{"value":"25.00","currency":"USD"},
            "daily_realized_pnl":{"value":"10.00","currency":"USD"},
            "initial_margin":{"value":"500.00","currency":"USD"},
            "available_margin":{"value":"2725.00","currency":"USD"},
            "liquidation_threshold":{"value":"1000.00","currency":"USD"},
            "liquidation_buffer_amount":{"value":"1725.00","currency":"USD"},
            "liquidation_buffer_percentage":"63.3",
            "total_pending_transfers_amount":{"value":"0.00","currency":"USD"},
            "funding_pnl":{"value":"0.00","currency":"USD"}}}"""

        assertThat(connector().fetchBalance(creds)).isEqualByComparingTo("1000")
    }

    @Test
    fun `reports the balance unavailable when the summary has no futures balance`() {
        balanceAnswer = """{"balance_summary":{"total_usd_balance":{"value":"3000.00","currency":"USD"}}}"""

        assertThatThrownBy { connector().fetchBalance(creds) }
            .isInstanceOfSatisfying(AppException::class.java) { assertThat(it.code).isEqualTo("BALANCE_UNAVAILABLE") }
    }
}
