// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.gateio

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

/** A stand-in Gate.io answers the balance path with a doc-shaped body. */
class GateioConnectorTest {

    private val creds = ExchangeCredentials("key", "secret")

    private lateinit var server: HttpServer
    private var answer = "{}"

    @BeforeEach
    fun startVenue() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v4/futures/usdt/accounts") { exchange -> respond(exchange, answer) }
        server.start()
    }

    private fun respond(exchange: HttpExchange, body: String) {
        val bytes = body.toByteArray()
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    @AfterEach
    fun stopVenue() = server.stop(0)

    private fun connector(): GateioConnector {
        val endpoint = AppProperties.ExchangeEndpoint("http://127.0.0.1:${server.address.port}")
        return GateioConnector(AppProperties(connectors = AppProperties.Connectors(gateio = endpoint)), ObjectMapper())
    }

    @Test
    fun `returns the USDT wallet total excluding unrealized pnl`() {
        answer = """{"user":10001,"currency":"USDT","total":"1250.75","unrealised_pnl":"-42.5",
            "position_margin":"300","order_margin":"0","available":"908.25","point":"0","bonus":"0",
            "in_dual_mode":false,"history":{"dnw":"1000","pnl":"260.1","fee":"-9.35","refr":"0","fund":"0"}}"""

        assertThat(connector().fetchBalance(creds)).isEqualByComparingTo("1250.75")
    }

    @Test
    fun `fails rather than reporting zero when the account has no total`() {
        answer = """{"user":10001,"currency":"USDT","unrealised_pnl":"0"}"""

        assertThatThrownBy { connector().fetchBalance(creds) }
            .isInstanceOfSatisfying(AppException::class.java) { assertThat(it.code).isEqualTo("BALANCE_UNAVAILABLE") }
    }

}
