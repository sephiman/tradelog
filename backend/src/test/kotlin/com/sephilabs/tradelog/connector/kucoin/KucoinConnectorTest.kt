// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.kucoin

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

/** A stand-in KuCoin answers the balance path with a doc-shaped body. */
class KucoinConnectorTest {

    private val creds = ExchangeCredentials("key", "secret", "pass")

    private lateinit var server: HttpServer
    private val answers = mutableMapOf<String, String>()
    private val requested = mutableListOf<String>()

    @BeforeEach
    fun startVenue() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/account-overview") { exchange -> 
            val query = exchange.requestURI.rawQuery
            requested += query
            respond(exchange, answers.getValue(query.substringAfter("currency=")))
         }
        server.start()
    }

    private fun respond(exchange: HttpExchange, body: String) {
        val bytes = body.toByteArray()
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    @AfterEach
    fun stopVenue() = server.stop(0)

    private fun connector(): KucoinConnector {
        val endpoint = AppProperties.ExchangeEndpoint("http://127.0.0.1:${server.address.port}")
        return KucoinConnector(AppProperties(connectors = AppProperties.Connectors(kucoin = endpoint)), ObjectMapper())
    }

    @Test
    fun `sums USDT and USDC margin balances excluding unrealized pnl`() {
        answers["USDT"] = overview("USDT", equity = "394.44", unrealised = "20.15")
        answers["USDC"] = overview("USDC", equity = "100", unrealised = "-5")

        assertThat(connector().fetchBalance(creds)).isEqualByComparingTo("479.29")
        assertThat(requested).containsExactly("currency=USDT", "currency=USDC")
    }

    @Test
    fun `fails rather than reporting zero when the overview has no equity`() {
        answers["USDT"] = """{"code":"200000","data":{"currency":"USDT"}}"""
        answers["USDC"] = overview("USDC", equity = "0", unrealised = "0")

        assertThatThrownBy { connector().fetchBalance(creds) }
            .isInstanceOfSatisfying(AppException::class.java) { assertThat(it.code).isEqualTo("BALANCE_UNAVAILABLE") }
    }

    private fun overview(currency: String, equity: String, unrealised: String): String =
        """{"code":"200000","data":{"accountEquity":$equity,"unrealisedPNL":$unrealised,"marginBalance":0,
            "positionMargin":0,"orderMargin":0,"frozenFunds":0,"availableBalance":0,"availableMargin":0,
            "currency":"$currency","riskRatio":0,"maxWithdrawAmount":0}}"""

}
