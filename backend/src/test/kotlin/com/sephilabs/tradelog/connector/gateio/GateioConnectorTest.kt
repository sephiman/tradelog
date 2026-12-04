// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.gateio

import com.fasterxml.jackson.databind.ObjectMapper
import com.sephilabs.tradelog.common.errors.AppException
import com.sephilabs.tradelog.config.AppProperties
import com.sephilabs.tradelog.connector.ContractSizes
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
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.time.Instant

/** A stand-in Gate.io answers the balance, positions and contracts paths with doc-shaped bodies. */
class GateioConnectorTest {

    private val creds = ExchangeCredentials("key", "secret")

    private lateinit var server: HttpServer
    private var answer = "{}"
    private var positionsAnswer = "[]"
    private var contractsAnswer = "[]"
    private val positionQueries = mutableListOf<String?>()

    @BeforeEach
    fun startVenue() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v4/futures/usdt/accounts") { exchange -> respond(exchange, answer) }
        server.createContext("/api/v4/futures/usdt/positions") { exchange ->
            positionQueries += exchange.requestURI.rawQuery
            respond(exchange, positionsAnswer)
        }
        server.createContext("/api/v4/futures/usdt/contracts") { exchange -> respond(exchange, contractsAnswer) }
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

    @Test
    fun `maps open longs and shorts in base units and skips zero-size rows`() {
        contractsAnswer = """[{"name":"BTC_USDT","quanto_multiplier":"0.0001"},{"name":"ETH_USDT","quanto_multiplier":"0.01"}]"""
        positionsAnswer = """[
            {"contract":"BTC_USDT","size":25,"mode":"single","entry_price":"60000","mark_price":"61000",
             "unrealised_pnl":"2.5","leverage":"10","cross_leverage_limit":"0","margin":"15.2",
             "liq_price":"54500.5","open_time":1733300000,"value":"152.5"},
            {"contract":"ETH_USDT","size":-300,"mode":"single","entry_price":"3000","mark_price":"2950",
             "unrealised_pnl":"150","leverage":"0","cross_leverage_limit":"20","margin":"450",
             "liq_price":"3400","open_time":1733310000},
            {"contract":"SOL_USDT","size":0,"mode":"single","entry_price":"0","mark_price":"230",
             "unrealised_pnl":"0","leverage":"5","margin":"0","liq_price":"0","open_time":0}]"""

        val positions = connector().fetchOpenPositions(creds)

        assertThat(positionQueries).containsExactly("holding=true")
        assertThat(positions).hasSize(2)
        val long = positions[0]
        assertThat(long.symbol).isEqualTo(Symbol("BTC", "USDT"))
        assertThat(long.side).isEqualTo(PositionSide.LONG)
        assertThat(long.qty).isEqualByComparingTo("0.0025")
        assertThat(long.entryPrice).isEqualByComparingTo("60000")
        assertThat(long.markPrice).isEqualByComparingTo("61000")
        assertThat(long.unrealizedPnl).isEqualByComparingTo("2.5")
        assertThat(long.leverage).isEqualByComparingTo("10")
        assertThat(long.margin).isEqualByComparingTo("15.2")
        assertThat(long.liquidationPrice).isEqualByComparingTo("54500.5")
        assertThat(long.openedAt).isEqualTo(Instant.ofEpochSecond(1733300000))
        assertThat(long.currency).isEqualTo("USDT")
        val short = positions[1]
        assertThat(short.symbol).isEqualTo(Symbol("ETH", "USDT"))
        assertThat(short.side).isEqualTo(PositionSide.SHORT)
        assertThat(short.qty).isEqualByComparingTo("3")
        assertThat(short.leverage).isEqualByComparingTo("20")
    }

    @Test
    fun `reads the short leg of a dual-mode position from its mode`() {
        val body = ObjectMapper().readTree("""[{"contract":"BTC_USDT","size":4,"mode":"dual_short","lever":"7"}]""")

        val position = connector().mapOpenRows(body, ContractSizes.of(mapOf("BTC_USDT" to BigDecimal("0.0001")))).single()

        assertThat(position.side).isEqualTo(PositionSide.SHORT)
        assertThat(position.leverage).isEqualByComparingTo("7")
    }

    @Test
    fun `leaves open position fields gate does not report null`() {
        val body = ObjectMapper().readTree("""[{"contract":"BTC_USDT","size":2,"liq_price":"0","open_time":0,"leverage":"0"}]""")

        val position = connector().mapOpenRows(body, ContractSizes.of(mapOf("BTC_USDT" to BigDecimal("0.0001")))).single()

        assertThat(position.qty).isEqualByComparingTo("0.0002")
        assertThat(position.entryPrice).isNull()
        assertThat(position.markPrice).isNull()
        assertThat(position.unrealizedPnl).isNull()
        assertThat(position.leverage).isNull()
        assertThat(position.margin).isNull()
        assertThat(position.liquidationPrice).isNull()
        assertThat(position.openedAt).isNull()
    }

}
