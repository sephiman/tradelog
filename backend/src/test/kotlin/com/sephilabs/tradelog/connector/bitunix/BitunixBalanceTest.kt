// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.bitunix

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

/** A stand-in Bitunix answers the futures account endpoint verbatim. */
class BitunixBalanceTest {

    private val creds = ExchangeCredentials("key", "secret")

    private lateinit var server: HttpServer
    private var accountAnswer = ""
    private var accountQuery: String? = null

    @BeforeEach
    fun startVenue() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/futures/account") { exchange ->
            accountQuery = exchange.requestURI.rawQuery
            val bytes = accountAnswer.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @AfterEach
    fun stopVenue() = server.stop(0)

    private fun connector(): BitunixConnector {
        val endpoint = AppProperties.ExchangeEndpoint("http://127.0.0.1:${server.address.port}")
        return BitunixConnector(AppProperties(connectors = AppProperties.Connectors(bitunix = endpoint)), ObjectMapper())
    }

    @Test
    fun `returns the usdt wallet balance excluding unrealized pnl`() {
        accountAnswer = """{"code":0,"msg":"Success","data":[{"marginCoin":"USDT","available":"1000","frozen":"5",
            "margin":"10","transfer":"1000","positionMode":"HEDGE","crossUnrealizedPNL":"2","isolationUnrealizedPNL":"0","bonus":"3"}]}"""

        assertThat(connector().fetchBalance(creds)).isEqualByComparingTo("1015")
        assertThat(accountQuery).isEqualTo("marginCoin=USDT")
    }

    @Test
    fun `an account without its margin figures is reported as unavailable rather than zero`() {
        accountAnswer = """{"code":0,"msg":"Success","data":[{"marginCoin":"USDT","available":"1000"}]}"""

        assertThatThrownBy { connector().fetchBalance(creds) }
            .isInstanceOfSatisfying(AppException::class.java) { assertThat(it.code).isEqualTo("BALANCE_UNAVAILABLE") }
    }
}
