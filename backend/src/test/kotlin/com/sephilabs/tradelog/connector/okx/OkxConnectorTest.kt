// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.okx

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

/** A stand-in OKX answers the trading-account balance endpoint in the documented shape. */
class OkxConnectorTest {

    private val creds = ExchangeCredentials("key", "secret", "passphrase")
    private lateinit var server: HttpServer
    private var details = ""

    @BeforeEach
    fun startVenue() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v5/account/balance") { exchange ->
            val body = """{"code":"0","msg":"","data":[{"totalEq":"5000","upl":"-7.5","uTime":"1705474164160",
                "details":[$details]}]}"""
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @AfterEach
    fun stopVenue() = server.stop(0)

    private fun connector(): OkxConnector {
        val endpoint = AppProperties.ExchangeEndpoint("http://127.0.0.1:${server.address.port}")
        return OkxConnector(AppProperties(connectors = AppProperties.Connectors(okx = endpoint)), ObjectMapper())
    }

    private fun detail(ccy: String, cashBal: String, upl: String) =
        """{"ccy":"$ccy","cashBal":"$cashBal","eq":"${cashBal.toBigDecimal() + upl.toBigDecimal()}","upl":"$upl",
            "availBal":"$cashBal","frozenBal":"0","disEq":"$cashBal","uTime":"1705449605015"}"""

    @Test
    fun `returns the USDT and USDC cash balance excluding unrealized pnl`() {
        details = "${detail("USDT", "4850.43", "-7.54")},${detail("USDC", "100", "2")}"

        assertThat(connector().fetchBalance(creds)).isEqualByComparingTo("4950.43")
    }

    @Test
    fun `fails as unavailable when the account reports no stablecoin detail`() {
        details = ""

        assertThatThrownBy { connector().fetchBalance(creds) }
            .isInstanceOf(AppException::class.java)
            .hasFieldOrPropertyWithValue("code", "BALANCE_UNAVAILABLE")
    }
}
