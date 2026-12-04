// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.lighter

import com.fasterxml.jackson.databind.ObjectMapper
import com.sephilabs.tradelog.common.errors.AppException
import com.sephilabs.tradelog.config.AppProperties
import com.sephilabs.tradelog.connector.ExchangeCredentials
import com.sephilabs.tradelog.connector.Symbol
import com.sephilabs.tradelog.position.PositionSide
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

    @Test
    fun `maps the token account's open positions`() {
        accountAnswer = """{"code":200,"total":1,"accounts":[{"code":0,"account_type":0,"index":42,"account_index":42,
            "l1_address":"0x00000000000000000000000000000000000000aa","available_balance":"900.00","collateral":"1500.25",
            "positions":[
              {"market_id":0,"symbol":"ETH","initial_margin_fraction":"5.00","open_order_count":0,"pending_order_count":0,
               "position_tied_order_count":0,"sign":1,"position":"18.0193","avg_entry_price":"2669.84",
               "position_value":"54306.566340","unrealized_pnl":"6197.829558","realized_pnl":"0.000000",
               "liquidation_price":"2191.1107231380406","margin_mode":0,"allocated_margin":"0.000000"},
              {"market_id":1,"symbol":"BTC","initial_margin_fraction":"10.00","sign":-1,"position":"0.01000",
               "avg_entry_price":"95000.0","position_value":"940.000000","unrealized_pnl":"10.000000",
               "liquidation_price":"0","margin_mode":1,"allocated_margin":"95.000000"},
              {"market_id":2,"symbol":"SOL","initial_margin_fraction":"10.00","sign":1,"position":"0.000",
               "avg_entry_price":"0","position_value":"0","unrealized_pnl":"0","liquidation_price":"0",
               "margin_mode":0,"allocated_margin":"0"}]}]}"""

        val positions = connector().fetchOpenPositions(creds)

        assertThat(positions).hasSize(2)
        val long = positions.first { it.side == PositionSide.LONG }
        assertThat(long.symbol).isEqualTo(Symbol("ETH", "USDC"))
        assertThat(long.qty).isEqualByComparingTo("18.0193")
        assertThat(long.entryPrice).isEqualByComparingTo("2669.84")
        assertThat(long.markPrice).isEqualByComparingTo("3013.8")
        assertThat(long.unrealizedPnl).isEqualByComparingTo("6197.829558")
        assertThat(long.leverage).isEqualByComparingTo("20")
        assertThat(long.margin).isNull()
        assertThat(long.liquidationPrice).isEqualByComparingTo("2191.1107231380406")
        assertThat(long.currency).isEqualTo("USDC")
        val short = positions.first { it.side == PositionSide.SHORT }
        assertThat(short.symbol).isEqualTo(Symbol("BTC", "USDC"))
        assertThat(short.qty).isEqualByComparingTo("0.01")
        assertThat(short.markPrice).isEqualByComparingTo("94000")
        assertThat(short.leverage).isEqualByComparingTo("10")
        assertThat(short.margin).isEqualByComparingTo("95")
        assertThat(short.liquidationPrice).isNull()
        assertThat(short.openedAt).isNull()
    }

    @Test
    fun `leaves position fields lighter omits null rather than zero`() {
        accountAnswer = """{"code":200,"total":1,"accounts":[{"code":0,"index":42,"account_index":42,
            "positions":[{"market_id":1,"symbol":"BTC","sign":-1,"position":"0.5"}]}]}"""

        val position = connector().fetchOpenPositions(creds).single()

        assertThat(position.side).isEqualTo(PositionSide.SHORT)
        assertThat(position.entryPrice).isNull()
        assertThat(position.markPrice).isNull()
        assertThat(position.unrealizedPnl).isNull()
        assertThat(position.leverage).isNull()
        assertThat(position.margin).isNull()
        assertThat(position.liquidationPrice).isNull()
    }
}
