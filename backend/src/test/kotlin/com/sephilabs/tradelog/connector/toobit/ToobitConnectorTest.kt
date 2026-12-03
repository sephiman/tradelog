// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.toobit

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

/** A stand-in Toobit answers the balance path with a doc-shaped body. */
class ToobitConnectorTest {

    private val creds = ExchangeCredentials("key", "secret")

    private lateinit var server: HttpServer
    private var answer = "{}"

    @BeforeEach
    fun startVenue() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/futures/balance") { exchange -> respond(exchange, answer) }
        server.start()
    }

    private fun respond(exchange: HttpExchange, body: String) {
        val bytes = body.toByteArray()
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    @AfterEach
    fun stopVenue() = server.stop(0)

    private fun connector(): ToobitConnector {
        val endpoint = AppProperties.ExchangeEndpoint("http://127.0.0.1:${server.address.port}")
        return ToobitConnector(AppProperties(connectors = AppProperties.Connectors(toobit = endpoint)), ObjectMapper())
    }

    @Test
    fun `returns the USDT wallet balance excluding unrealized pnl`() {
        answer = """[{"coin":"USDT","balance":"1520.5","availableBalance":"1399.02","positionMargin":"111.98",
            "orderMargin":"9.5","crossUnRealizedPnl":"10.01","coupon":"0"}]"""

        assertThat(connector().fetchBalance(creds)).isEqualByComparingTo("1520.5")
    }

    @Test
    fun `fails rather than reporting zero when no stablecoin row is returned`() {
        answer = "[]"

        assertThatThrownBy { connector().fetchBalance(creds) }
            .isInstanceOfSatisfying(AppException::class.java) { assertThat(it.code).isEqualTo("BALANCE_UNAVAILABLE") }
    }

}
