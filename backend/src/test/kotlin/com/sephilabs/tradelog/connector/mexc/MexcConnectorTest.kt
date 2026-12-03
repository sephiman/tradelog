// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.mexc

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

/** A stand-in MEXC answers the balance path with a doc-shaped body. */
class MexcConnectorTest {

    private val creds = ExchangeCredentials("key", "secret")

    private lateinit var server: HttpServer
    private var answer = "{}"

    @BeforeEach
    fun startVenue() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/private/account/assets") { exchange -> respond(exchange, answer) }
        server.start()
    }

    private fun respond(exchange: HttpExchange, body: String) {
        val bytes = body.toByteArray()
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    @AfterEach
    fun stopVenue() = server.stop(0)

    private fun connector(): MexcConnector {
        val endpoint = AppProperties.ExchangeEndpoint("http://127.0.0.1:${server.address.port}")
        return MexcConnector(AppProperties(connectors = AppProperties.Connectors(mexc = endpoint)), ObjectMapper())
    }

    @Test
    fun `returns stablecoin equity minus unrealized pnl and ignores other assets`() {
        answer = """{"success":true,"code":0,"data":[
            {"currency":"USDT","positionMargin":120.5,"availableBalance":880.2,"cashBalance":880.2,"frozenBalance":0,
             "equity":1015.7,"unrealized":15.0,"bonus":0,"availableCash":880.2,"availableOpen":880.2,"debtAmount":0},
            {"currency":"USDC","positionMargin":0,"availableBalance":50,"cashBalance":50,"frozenBalance":0,
             "equity":48.0,"unrealized":-2.0,"bonus":0},
            {"currency":"BTC","positionMargin":0,"availableBalance":0.01,"cashBalance":0.01,"frozenBalance":0,
             "equity":0.01,"unrealized":0,"bonus":0}]}"""

        assertThat(connector().fetchBalance(creds)).isEqualByComparingTo("1050.7")
    }

    @Test
    fun `fails rather than reporting zero when no stablecoin asset is listed`() {
        answer = """{"success":true,"code":0,"data":[]}"""

        assertThatThrownBy { connector().fetchBalance(creds) }
            .isInstanceOfSatisfying(AppException::class.java) { assertThat(it.code).isEqualTo("BALANCE_UNAVAILABLE") }
    }

}
