// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.coinbase

import com.fasterxml.jackson.databind.ObjectMapper
import com.sephilabs.tradelog.common.errors.AppException
import com.sephilabs.tradelog.config.AppProperties
import com.sephilabs.tradelog.connector.ExchangeCredentials
import com.sephilabs.tradelog.connector.Symbol
import com.sephilabs.tradelog.position.PositionSide
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.util.UUID

/** A stand-in JSON-RPC gateway answers the token exchange, `private/get_account_summaries` and `private/get_positions`. */
class CoinbaseFuturesConnectorTest {

    // A fresh key name per test, since access tokens are cached per key across connector instances.
    private val creds = ExchangeCredentials("key-${UUID.randomUUID()}", "GqgizGEd42bKhI4h3fIQhfO0Qp/HSTROpyO/HiuoY0I=")
    private val mapper = ObjectMapper()

    private lateinit var server: HttpServer
    private var summariesAnswer = ""
    private val summaryAuthHeaders = mutableListOf<String?>()
    private var positionsAnswer = ""
    private val positionsParams = mutableListOf<String>()

    @BeforeEach
    fun startVenue() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v2") { exchange ->
            val request = mapper.readTree(exchange.requestBody)
            val method = request.path("method").asText()
            when (method) {
                "public/auth" -> respond(exchange, """{"jsonrpc":"2.0","id":1,"result":{"access_token":"drb-token","expires_in":900}}""")
                "private/get_account_summaries" -> {
                    summaryAuthHeaders += exchange.requestHeaders.getFirst("Authorization")
                    respond(exchange, summariesAnswer)
                }
                "private/get_positions" -> {
                    positionsParams += request.path("params").toString()
                    respond(exchange, positionsAnswer)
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

    @Test
    fun `maps open long and short perpetual positions in base units`() {
        positionsAnswer = """{"jsonrpc":"2.0","id":1,"result":[
            {"instrument_name":"BTC_USDC-PERPETUAL","kind":"future","user_id":7,"direction":"buy","size":32500,
             "size_currency":0.5,"average_price":64000,"mark_price":65000,"index_price":64990,"delta":0.5,
             "initial_margin":3250,"maintenance_margin":1625,"settlement_price":64800,"total_profit_loss":500,
             "floating_profit_loss":500,"realized_profit_loss":0,"leverage":10,"estimated_liquidation_price":null},
            {"instrument_name":"ETH_USDC-PERPETUAL","kind":"future","user_id":7,"direction":"sell","size":-6200,
             "size_currency":-2,"average_price":3000,"mark_price":3100,"index_price":3099,"delta":-2,
             "initial_margin":620,"maintenance_margin":310,"settlement_price":3050,"total_profit_loss":-200,
             "floating_profit_loss":-200,"realized_profit_loss":0,"leverage":5,"estimated_liquidation_price":3600}]}"""

        val positions = connector().fetchOpenPositions(creds)

        val params = mapper.readTree(positionsParams.single())
        assertThat(params.path("currency").asText()).isEqualTo("USDC")
        assertThat(params.path("kind").asText()).isEqualTo("future")
        assertThat(positions).hasSize(2)
        val long = positions[0]
        assertThat(long.symbol).isEqualTo(Symbol("BTC", "USDC"))
        assertThat(long.side).isEqualTo(PositionSide.LONG)
        assertThat(long.qty).isEqualByComparingTo("0.5")
        assertThat(long.entryPrice).isEqualByComparingTo("64000")
        assertThat(long.markPrice).isEqualByComparingTo("65000")
        assertThat(long.unrealizedPnl).isEqualByComparingTo("500")
        assertThat(long.leverage).isEqualByComparingTo("10")
        assertThat(long.margin).isEqualByComparingTo("3250")
        assertThat(long.liquidationPrice).isNull()
        assertThat(long.currency).isEqualTo("USDC")
        val short = positions[1]
        assertThat(short.side).isEqualTo(PositionSide.SHORT)
        assertThat(short.qty).isEqualByComparingTo("2")
        assertThat(short.unrealizedPnl).isEqualByComparingTo("-200")
        assertThat(short.liquidationPrice).isEqualByComparingTo("3600")
    }

    @Test
    fun `skips flat open positions`() {
        positionsAnswer = """{"jsonrpc":"2.0","id":1,"result":[
            {"instrument_name":"BTC_USDC-PERPETUAL","kind":"future","direction":"zero","size":0,"size_currency":0,
             "average_price":0,"mark_price":65000,"floating_profit_loss":0}]}"""

        assertThat(connector().fetchOpenPositions(creds)).isEmpty()
    }

    @Test
    fun `leaves open position fields the gateway omits null rather than zero`() {
        positionsAnswer = """{"jsonrpc":"2.0","id":1,"result":[
            {"instrument_name":"SOL_USDC-PERPETUAL","kind":"future","direction":"sell","size":-1500,"size_currency":-10}]}"""

        val position = connector().fetchOpenPositions(creds).single()

        assertThat(position.side).isEqualTo(PositionSide.SHORT)
        assertThat(position.qty).isEqualByComparingTo("10")
        assertThat(position.entryPrice).isNull()
        assertThat(position.markPrice).isNull()
        assertThat(position.unrealizedPnl).isNull()
        assertThat(position.leverage).isNull()
        assertThat(position.margin).isNull()
        assertThat(position.liquidationPrice).isNull()
        assertThat(position.openedAt).isNull()
    }
}
