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
import java.util.UUID

/** A stand-in JSON-RPC gateway answers the token exchange and `private/get_account_summaries`. */
class CoinbaseFuturesConnectorTest {

    // A fresh key name per test, since access tokens are cached per key across connector instances.
    private val creds = ExchangeCredentials("key-${UUID.randomUUID()}", "GqgizGEd42bKhI4h3fIQhfO0Qp/HSTROpyO/HiuoY0I=")
    private val mapper = ObjectMapper()

    private lateinit var server: HttpServer
    private var summariesAnswer = ""
    private val summaryAuthHeaders = mutableListOf<String?>()

    @BeforeEach
    fun startVenue() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v2") { exchange ->
            val method = mapper.readTree(exchange.requestBody).path("method").asText()
            when (method) {
                "public/auth" -> respond(exchange, """{"jsonrpc":"2.0","id":1,"result":{"access_token":"drb-token","expires_in":900}}""")
                "private/get_account_summaries" -> {
                    summaryAuthHeaders += exchange.requestHeaders.getFirst("Authorization")
                    respond(exchange, summariesAnswer)
                }
                else -> respond(exchange, """{"jsonrpc":"2.0","id":1,"error":{"code":-32601,"message":"Method not found"}}""")
            }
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

    private fun connector(): CoinbaseFuturesConnector {
        val endpoint = AppProperties.ExchangeEndpoint("http://127.0.0.1:${server.address.port}")
        return CoinbaseFuturesConnector(AppProperties(connectors = AppProperties.Connectors(coinbaseFutures = endpoint)), mapper)
    }

    @Test
    fun `returns the USDC and USDT cash balance excluding unrealized pnl`() {
        summariesAnswer = """{"jsonrpc":"2.0","id":1,"result":{"summaries":[
            {"currency":"BTC","balance":0.25,"equity":0.25,"session_upl":0,"margin_model":"segregated_sm"},
            {"currency":"USDC","balance":1500.75,"equity":1620.75,"margin_balance":1620.75,"session_upl":120,
             "session_rpl":-3.5,"futures_session_upl":120,"total_pl":140,"available_funds":1400,"margin_model":"segregated_sm"},
            {"currency":"USDT","balance":499.25,"equity":489.25,"session_upl":-10,"margin_model":"segregated_sm"}]}}"""

        assertThat(connector().fetchBalance(creds)).isEqualByComparingTo("2000")
        assertThat(summaryAuthHeaders).containsExactly("Bearer drb-token")
    }

    @Test
    fun `reports the balance unavailable when no stablecoin summary comes back`() {
        summariesAnswer = """{"jsonrpc":"2.0","id":1,"result":{"summaries":[{"currency":"BTC","balance":0.25}]}}"""

        assertThatThrownBy { connector().fetchBalance(creds) }
            .isInstanceOfSatisfying(AppException::class.java) { assertThat(it.code).isEqualTo("BALANCE_UNAVAILABLE") }
    }
}
