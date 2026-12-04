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

/** A stand-in Advanced Trade API answers the CFM balance summary, CFM positions and products with doc-shaped bodies. */
class CoinbaseEuFuturesConnectorTest {

    private val creds = ExchangeCredentials("organizations/org/apiKeys/key", "GqgizGEd42bKhI4h3fIQhfO0Qp/HSTROpyO/HiuoY0I=")

    private lateinit var server: HttpServer
    private var balanceAnswer = ""
    private var positionsAnswer = ""
    private val contractSizes = mapOf("BIT-28JUL23-CDE" to "0.01", "ET-28JUL23-CDE" to "0.1")
    private val productRequests = mutableListOf<String>()

    @BeforeEach
    fun startVenue() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v3/brokerage/cfm/balance_summary") { exchange -> respond(exchange, balanceAnswer) }
        server.createContext("/api/v3/brokerage/cfm/positions") { exchange -> respond(exchange, positionsAnswer) }
        server.createContext("/api/v3/brokerage/products/") { exchange ->
            val productId = exchange.requestURI.path.substringAfterLast('/')
            productRequests += productId
            respond(
                exchange,
                """{"product_id":"$productId","product_type":"FUTURE",
                    "future_product_details":{"venue":"cde","contract_code":"BIT","contract_size":"${contractSizes[productId]}",
                    "contract_root_unit":"BTC","contract_expiry_type":"EXPIRING"}}""",
            )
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

    private fun connector(): CoinbaseEuFuturesConnector {
        val endpoint = AppProperties.ExchangeEndpoint("http://127.0.0.1:${server.address.port}")
        return CoinbaseEuFuturesConnector(AppProperties(connectors = AppProperties.Connectors(coinbaseEu = endpoint)), ObjectMapper())
    }

    @Test
    fun `returns the futures account cash balance excluding unrealized pnl`() {
        balanceAnswer = """{"balance_summary":{
            "futures_buying_power":{"value":"1500.00","currency":"USD"},
            "total_usd_balance":{"value":"3000.00","currency":"USD"},
            "cbi_usd_balance":{"value":"2000.00","currency":"USD"},
            "cfm_usd_balance":{"value":"1000.00","currency":"USD"},
            "total_open_orders_hold_amount":{"value":"300.00","currency":"USD"},
            "unrealized_pnl":{"value":"25.00","currency":"USD"},
            "daily_realized_pnl":{"value":"10.00","currency":"USD"},
            "initial_margin":{"value":"500.00","currency":"USD"},
            "available_margin":{"value":"2725.00","currency":"USD"},
            "liquidation_threshold":{"value":"1000.00","currency":"USD"},
            "liquidation_buffer_amount":{"value":"1725.00","currency":"USD"},
            "liquidation_buffer_percentage":"63.3",
            "total_pending_transfers_amount":{"value":"0.00","currency":"USD"},
            "funding_pnl":{"value":"0.00","currency":"USD"}}}"""

        assertThat(connector().fetchBalance(creds)).isEqualByComparingTo("1000")
    }

    @Test
    fun `reports the balance unavailable when the summary has no futures balance`() {
        balanceAnswer = """{"balance_summary":{"total_usd_balance":{"value":"3000.00","currency":"USD"}}}"""

        assertThatThrownBy { connector().fetchBalance(creds) }
            .isInstanceOfSatisfying(AppException::class.java) { assertThat(it.code).isEqualTo("BALANCE_UNAVAILABLE") }
    }

    @Test
    fun `maps open long and short futures positions with contracts scaled to base units`() {
        positionsAnswer = """{"positions":[
            {"product_id":"BIT-28JUL23-CDE","expiration_time":"2023-07-28T15:00:00Z","side":"LONG",
             "number_of_contracts":"5","current_price":"30500","avg_entry_price":"30000","unrealized_pnl":"25",
             "daily_realized_pnl":"0"},
            {"product_id":"ET-28JUL23-CDE","expiration_time":"2023-07-28T15:00:00Z","side":"SHORT",
             "number_of_contracts":"3","current_price":"1900","avg_entry_price":"1950","unrealized_pnl":"15",
             "daily_realized_pnl":"2"}]}"""

        val positions = connector().fetchOpenPositions(creds)

        assertThat(positions).hasSize(2)
        val long = positions[0]
        assertThat(long.symbol).isEqualTo(Symbol("BIT", "USD"))
        assertThat(long.side).isEqualTo(PositionSide.LONG)
        assertThat(long.qty).isEqualByComparingTo("0.05")
        assertThat(long.entryPrice).isEqualByComparingTo("30000")
        assertThat(long.markPrice).isEqualByComparingTo("30500")
        assertThat(long.unrealizedPnl).isEqualByComparingTo("25")
        assertThat(long.currency).isEqualTo("USD")
        val short = positions[1]
        assertThat(short.side).isEqualTo(PositionSide.SHORT)
        assertThat(short.qty).isEqualByComparingTo("0.3")
        assertThat(short.unrealizedPnl).isEqualByComparingTo("15")
    }

    @Test
    fun `skips zero-size futures positions without looking up their product`() {
        positionsAnswer = """{"positions":[
            {"product_id":"BIT-28JUL23-CDE","side":"LONG","number_of_contracts":"0","current_price":"30500",
             "avg_entry_price":"0","unrealized_pnl":"0"}]}"""

        assertThat(connector().fetchOpenPositions(creds)).isEmpty()
        assertThat(productRequests).isEmpty()
    }

    @Test
    fun `leaves futures position fields the venue does not report null`() {
        positionsAnswer = """{"positions":[{"product_id":"BIT-28JUL23-CDE","side":"SHORT","number_of_contracts":"2"}]}"""

        val position = connector().fetchOpenPositions(creds).single()

        assertThat(position.qty).isEqualByComparingTo("0.02")
        assertThat(position.entryPrice).isNull()
        assertThat(position.markPrice).isNull()
        assertThat(position.unrealizedPnl).isNull()
        assertThat(position.leverage).isNull()
        assertThat(position.margin).isNull()
        assertThat(position.liquidationPrice).isNull()
        assertThat(position.openedAt).isNull()
    }
}
