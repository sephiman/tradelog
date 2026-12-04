// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.mexc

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

/** A stand-in MEXC answers the balance, open-positions and contract-detail paths with doc-shaped bodies. */
class MexcConnectorTest {

    private val creds = ExchangeCredentials("key", "secret")

    private lateinit var server: HttpServer
    private var answer = "{}"
    private var positionsAnswer = """{"success":true,"code":0,"data":[]}"""
    private var detailAnswer = """{"success":true,"code":0,"data":[]}"""

    @BeforeEach
    fun startVenue() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/private/account/assets") { exchange -> respond(exchange, answer) }
        server.createContext("/api/v1/private/position/open_positions") { exchange -> respond(exchange, positionsAnswer) }
        server.createContext("/api/v1/contract/detail") { exchange -> respond(exchange, detailAnswer) }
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

    @Test
    fun `maps open longs and shorts in base units and skips zero-size rows`() {
        detailAnswer = """{"success":true,"code":0,"data":[
            {"symbol":"BTC_USDT","contractSize":0.0001},{"symbol":"ETH_USDT","contractSize":0.01}]}"""
        positionsAnswer = """{"success":true,"code":0,"data":[
            {"positionId":1394650,"symbol":"BTC_USDT","positionType":1,"openType":1,"state":1,"holdVol":250,
             "frozenVol":0,"closeVol":0,"holdAvgPrice":60010.5,"openAvgPrice":60000,"closeAvgPrice":0,
             "liquidatePrice":54500.5,"oim":15.2,"im":15.2,"holdFee":0,"realised":-0.0073,"leverage":10,
             "createTime":1733300000000,"updateTime":1733300500000,"autoAddIm":false,"unRealizedPnl":2.5},
            {"positionId":1394651,"symbol":"ETH_USDT","positionType":2,"openType":2,"state":1,"holdVol":300,
             "holdAvgPrice":3000,"openAvgPrice":3000,"liquidatePrice":3400,"im":450,"leverage":20,
             "createTime":1733310000000,"updateTime":1733310000000,"unRealizedPnl":150},
            {"positionId":1394652,"symbol":"SOL_USDT","positionType":1,"openType":1,"state":1,"holdVol":0,
             "openAvgPrice":230,"im":0,"leverage":5,"createTime":1733320000000}]}"""

        val positions = connector().fetchOpenPositions(creds)

        assertThat(positions).hasSize(2)
        val long = positions[0]
        assertThat(long.symbol).isEqualTo(Symbol("BTC", "USDT"))
        assertThat(long.side).isEqualTo(PositionSide.LONG)
        assertThat(long.qty).isEqualByComparingTo("0.025")
        assertThat(long.entryPrice).isEqualByComparingTo("60000")
        assertThat(long.markPrice).isNull()
        assertThat(long.unrealizedPnl).isEqualByComparingTo("2.5")
        assertThat(long.leverage).isEqualByComparingTo("10")
        assertThat(long.margin).isEqualByComparingTo("15.2")
        assertThat(long.liquidationPrice).isEqualByComparingTo("54500.5")
        assertThat(long.openedAt).isEqualTo(Instant.ofEpochMilli(1733300000000))
        assertThat(long.currency).isEqualTo("USDT")
        val short = positions[1]
        assertThat(short.symbol).isEqualTo(Symbol("ETH", "USDT"))
        assertThat(short.side).isEqualTo(PositionSide.SHORT)
        assertThat(short.qty).isEqualByComparingTo("3")
        assertThat(short.unrealizedPnl).isEqualByComparingTo("150")
    }

    @Test
    fun `skips coin-margined and closed rows among open positions`() {
        val body = ObjectMapper().readTree("""{"success":true,"code":0,"data":[
            {"symbol":"BTC_USD","positionType":1,"state":1,"holdVol":100},
            {"symbol":"BTC_USDT","positionType":1,"state":3,"holdVol":100}]}""")

        assertThat(connector().mapOpenRows(body, ContractSizes.NONE)).isEmpty()
    }

    @Test
    fun `leaves open position fields mexc does not report null`() {
        val body = ObjectMapper().readTree("""{"success":true,"code":0,"data":[
            {"symbol":"BTC_USDC","positionType":2,"state":1,"holdVol":3,"liquidatePrice":0}]}""")

        val position = connector().mapOpenRows(body, ContractSizes.of(mapOf("BTC_USDC" to BigDecimal("0.0001")))).single()

        assertThat(position.side).isEqualTo(PositionSide.SHORT)
        assertThat(position.qty).isEqualByComparingTo("0.0003")
        assertThat(position.currency).isEqualTo("USDC")
        assertThat(position.entryPrice).isNull()
        assertThat(position.markPrice).isNull()
        assertThat(position.unrealizedPnl).isNull()
        assertThat(position.leverage).isNull()
        assertThat(position.margin).isNull()
        assertThat(position.liquidationPrice).isNull()
        assertThat(position.openedAt).isNull()
    }

}
