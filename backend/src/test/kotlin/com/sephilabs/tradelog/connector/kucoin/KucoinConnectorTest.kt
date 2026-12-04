// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.kucoin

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

/** A stand-in KuCoin answers the balance, positions and contracts paths with doc-shaped bodies. */
class KucoinConnectorTest {

    private val creds = ExchangeCredentials("key", "secret", "pass")

    private lateinit var server: HttpServer
    private val answers = mutableMapOf<String, String>()
    private val requested = mutableListOf<String>()
    private var positionsAnswer = """{"code":"200000","data":[]}"""
    private var contractsAnswer = """{"code":"200000","data":[]}"""

    @BeforeEach
    fun startVenue() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/account-overview") { exchange -> 
            val query = exchange.requestURI.rawQuery
            requested += query
            respond(exchange, answers.getValue(query.substringAfter("currency=")))
         }
        server.createContext("/api/v1/positions") { exchange -> respond(exchange, positionsAnswer) }
        server.createContext("/api/v1/contracts/active") { exchange -> respond(exchange, contractsAnswer) }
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

    @Test
    fun `maps open longs and shorts in base units and skips zero-size rows`() {
        contractsAnswer = """{"code":"200000","data":[
            {"symbol":"XBTUSDTM","multiplier":0.001,"isInverse":false},
            {"symbol":"ETHUSDTM","multiplier":0.01,"isInverse":false}]}"""
        positionsAnswer = """{"code":"200000","data":[
            ${position("XBTUSDTM", qty = "25", side = "LONG", liq = "54500.5", opened = "1733300000000")},
            ${position("ETHUSDTM", qty = "-300", side = "BOTH", liq = "3400", opened = "1733310000000")},
            ${position("SOLUSDTM", qty = "0", side = "BOTH", liq = "0", opened = "1733320000000")}]}"""

        val positions = connector().fetchOpenPositions(creds)

        assertThat(positions).hasSize(2)
        val long = positions[0]
        assertThat(long.symbol).isEqualTo(Symbol("BTC", "USDT"))
        assertThat(long.side).isEqualTo(PositionSide.LONG)
        assertThat(long.qty).isEqualByComparingTo("0.025")
        assertThat(long.entryPrice).isEqualByComparingTo("60000")
        assertThat(long.markPrice).isEqualByComparingTo("61000")
        assertThat(long.unrealizedPnl).isEqualByComparingTo("2.5")
        assertThat(long.leverage).isEqualByComparingTo("6")
        assertThat(long.margin).isEqualByComparingTo("20.0027333373")
        assertThat(long.liquidationPrice).isEqualByComparingTo("54500.5")
        assertThat(long.openedAt).isEqualTo(Instant.ofEpochMilli(1733300000000))
        assertThat(long.currency).isEqualTo("USDT")
        val short = positions[1]
        assertThat(short.symbol).isEqualTo(Symbol("ETH", "USDT"))
        assertThat(short.side).isEqualTo(PositionSide.SHORT)
        assertThat(short.qty).isEqualByComparingTo("3")
    }

    @Test
    fun `skips inverse and closed rows among open positions`() {
        val body = ObjectMapper().readTree("""{"code":"200000","data":[
            {"symbol":"XBTUSDM","currentQty":100,"isOpen":true,"isInverse":true,"settleCurrency":"XBT"},
            {"symbol":"XBTUSDTM","currentQty":5,"isOpen":false,"isInverse":false,"settleCurrency":"USDT"}]}""")

        assertThat(connector().mapOpenRows(body, ContractSizes.NONE)).isEmpty()
    }

    @Test
    fun `leaves open position fields kucoin does not report null`() {
        val body = ObjectMapper().readTree("""{"code":"200000","data":[
            {"symbol":"XBTUSDCM","currentQty":-4,"isOpen":true,"liquidationPrice":0,"settleCurrency":"USDC"}]}""")

        val position = connector().mapOpenRows(body, ContractSizes.of(mapOf("XBTUSDCM" to BigDecimal("0.001")))).single()

        assertThat(position.symbol).isEqualTo(Symbol("BTC", "USDC"))
        assertThat(position.side).isEqualTo(PositionSide.SHORT)
        assertThat(position.qty).isEqualByComparingTo("0.004")
        assertThat(position.currency).isEqualTo("USDC")
        assertThat(position.entryPrice).isNull()
        assertThat(position.markPrice).isNull()
        assertThat(position.unrealizedPnl).isNull()
        assertThat(position.leverage).isNull()
        assertThat(position.margin).isNull()
        assertThat(position.liquidationPrice).isNull()
        assertThat(position.openedAt).isNull()
    }

    private fun position(symbol: String, qty: String, side: String, liq: String, opened: String): String =
        """{"id":"500000000001478576","symbol":"$symbol","autoDeposit":true,"crossMode":false,"maintMarginReq":0.004,
            "riskLimit":500000,"realLeverage":5.9,"delevPercentage":0.05,"openingTimestamp":$opened,
            "currentTimestamp":1759458415086,"currentQty":$qty,"currentCost":120.0164,"isOpen":true,
            "markPrice":61000,"markValue":120.00957,"posInit":20.0027333373,"posMargin":20.0027333373,
            "maintMargin":19.9959033373,"realisedPnl":-0.07200984,"unrealisedPnl":2.5,"avgEntryPrice":60000,
            "liquidationPrice":$liq,"bankruptPrice":100013.67,"settleCurrency":"USDT","isInverse":false,
            "marginMode":"ISOLATED","positionSide":"$side","leverage":6.0}"""

}
