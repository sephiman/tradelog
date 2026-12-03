// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.lighter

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

/** A stand-in Lighter answers `/api/v1/account` with a DetailedAccounts body for the token's account index. */
class LighterConnectorTest {

    private val creds = ExchangeCredentials("ro:42:all:1767225600:deadbeef", "")

    private lateinit var server: HttpServer
    private val requests = mutableListOf<Pair<String, String?>>()
    private var accountAnswer = ""

    @BeforeEach
    fun startVenue() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/account") { exchange ->
            requests += exchange.requestURI.rawQuery to exchange.requestHeaders.getFirst("Authorization")
            val bytes = accountAnswer.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @AfterEach
    fun stopVenue() = server.stop(0)

    private fun connector(): LighterConnector {
        val endpoint = AppProperties.ExchangeEndpoint("http://127.0.0.1:${server.address.port}")
        return LighterConnector(AppProperties(connectors = AppProperties.Connectors(lighter = endpoint)), ObjectMapper())
    }

    @Test
    fun `returns the account collateral excluding unrealized pnl`() {
        accountAnswer = """{"code":200,"total":1,"accounts":[{"code":0,"account_type":0,"index":42,"account_index":42,
            "l1_address":"0x00000000000000000000000000000000000000aa","available_balance":"900.00",
            "collateral":"1500.25","total_asset_value":"1480.25","cross_asset_value":"1480.25",
            "positions":[{"market_id":1,"symbol":"BTC","sign":1,"position":"0.01","avg_entry_price":"95000",
            "position_value":"930","unrealized_pnl":"-20.00","realized_pnl":"0"}],
            "assets":[{"symbol":"USDC","asset_id":3,"balance":"1500.25","locked_balance":"0"}]}]}"""

        assertThat(connector().fetchBalance(creds)).isEqualByComparingTo("1500.25")
        val (query, auth) = requests.single()
        assertThat(query).contains("by=index").contains("value=42")
        assertThat(auth).isEqualTo(creds.apiKey)
    }

    @Test
    fun `fails as unavailable when the reply lacks the token's account`() {
        accountAnswer = """{"code":200,"total":0,"accounts":[]}"""

        assertThatThrownBy { connector().fetchBalance(creds) }
            .isInstanceOf(AppException::class.java)
            .hasFieldOrPropertyWithValue("code", "BALANCE_UNAVAILABLE")
    }
}
