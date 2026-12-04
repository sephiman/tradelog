// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.hyperliquid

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

/** A stand-in Hyperliquid answers `/info` with a clearinghouseState body shaped like the docs' example. */
class HyperliquidConnectorTest {

    private val creds = ExchangeCredentials("0x00000000000000000000000000000000000000aa", "")

    private lateinit var server: HttpServer
    private val requestBodies = mutableListOf<String>()
    private var stateAnswer = ""

    @BeforeEach
    fun startVenue() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/info") { exchange ->
            requestBodies += exchange.requestBody.readAllBytes().decodeToString()
            val bytes = stateAnswer.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @AfterEach
    fun stopVenue() = server.stop(0)

    private fun connector(): HyperliquidConnector {
        val endpoint = AppProperties.ExchangeEndpoint("http://127.0.0.1:${server.address.port}")
        return HyperliquidConnector(AppProperties(connectors = AppProperties.Connectors(hyperliquid = endpoint)), ObjectMapper())
    }

    private fun position(coin: String, unrealizedPnl: String) =
        """{"position":{"coin":"$coin","entryPx":"2986.3","leverage":{"type":"cross","value":20},"marginUsed":"4.96",
            "positionValue":"100.02","szi":"0.0335","unrealizedPnl":"$unrealizedPnl"},"type":"oneWay"}"""

    @Test
    fun `returns the account value excluding unrealized pnl of open positions`() {
        stateAnswer = """{"assetPositions":[${position("ETH", "-10.5")},${position("BTC", "4.25")}],
            "crossMarginSummary":{"accountValue":"13103.75","totalMarginUsed":"0","totalNtlPos":"0","totalRawUsd":"13103.75"},
            "marginSummary":{"accountValue":"13103.75","totalMarginUsed":"4.96","totalNtlPos":"100.02","totalRawUsd":"13003.73"},
            "time":1708622398623,"withdrawable":"13000.0"}"""

        assertThat(connector().fetchBalance(creds)).isEqualByComparingTo("13110.00")
        assertThat(requestBodies.single()).contains("\"clearinghouseState\"").contains(creds.apiKey)
    }

    @Test
    fun `fails as unavailable when the reply has no margin summary`() {
        stateAnswer = """{"assetPositions":[],"time":1708622398623}"""

        assertThatThrownBy { connector().fetchBalance(creds) }
            .isInstanceOf(AppException::class.java)
            .hasFieldOrPropertyWithValue("code", "BALANCE_UNAVAILABLE")
    }

    @Test
    fun `maps open perp positions from the clearinghouse state`() {
        stateAnswer = """{"assetPositions":[
            {"position":{"coin":"ETH","cumFunding":{"allTime":"514.085417","sinceChange":"0.0","sinceOpen":"0.0"},
              "entryPx":"2986.3","leverage":{"rawUsd":"-95.059824","type":"isolated","value":20},
              "liquidationPx":"2866.26936529","marginUsed":"4.967826","maxLeverage":50,"positionValue":"100.02765",
              "returnOnEquity":"-0.0026789","szi":"0.0335","unrealizedPnl":"-0.0134"},"type":"oneWay"},
            {"position":{"coin":"BTC","entryPx":"95000.0","leverage":{"type":"cross","value":10},
              "liquidationPx":null,"marginUsed":"190.0","maxLeverage":40,"positionValue":"1900.0",
              "returnOnEquity":"0.0","szi":"-0.02","unrealizedPnl":"0.0"},"type":"oneWay"},
            {"position":{"coin":"SOL","entryPx":"150.0","leverage":{"type":"cross","value":5},"marginUsed":"0.0",
              "positionValue":"0.0","szi":"0.0","unrealizedPnl":"0.0"},"type":"oneWay"}],
            "marginSummary":{"accountValue":"13109.482328","totalMarginUsed":"194.967826","totalNtlPos":"2000.02765","totalRawUsd":"13009.454678"},
            "time":1708622398623,"withdrawable":"13104.514502"}"""

        val positions = connector().fetchOpenPositions(creds)

        assertThat(positions).hasSize(2)
        val long = positions.first { it.side == PositionSide.LONG }
        assertThat(long.symbol).isEqualTo(Symbol("ETH", "USDC"))
        assertThat(long.qty).isEqualByComparingTo("0.0335")
        assertThat(long.entryPrice).isEqualByComparingTo("2986.3")
        assertThat(long.markPrice).isEqualByComparingTo("2985.9")
        assertThat(long.unrealizedPnl).isEqualByComparingTo("-0.0134")
        assertThat(long.leverage).isEqualByComparingTo("20")
        assertThat(long.margin).isEqualByComparingTo("4.967826")
        assertThat(long.liquidationPrice).isEqualByComparingTo("2866.26936529")
        assertThat(long.currency).isEqualTo("USDC")
        val short = positions.first { it.side == PositionSide.SHORT }
        assertThat(short.symbol).isEqualTo(Symbol("BTC", "USDC"))
        assertThat(short.qty).isEqualByComparingTo("0.02")
        assertThat(short.markPrice).isEqualByComparingTo("95000")
        assertThat(short.liquidationPrice).isNull()
        assertThat(short.openedAt).isNull()
    }

    @Test
    fun `leaves fields the clearinghouse state omits null rather than zero`() {
        stateAnswer = """{"assetPositions":[{"position":{"coin":"ETH","szi":"-1.5"},"type":"oneWay"}],"time":1708622398623}"""

        val position = connector().fetchOpenPositions(creds).single()

        assertThat(position.side).isEqualTo(PositionSide.SHORT)
        assertThat(position.qty).isEqualByComparingTo("1.5")
        assertThat(position.entryPrice).isNull()
        assertThat(position.markPrice).isNull()
        assertThat(position.unrealizedPnl).isNull()
        assertThat(position.leverage).isNull()
        assertThat(position.margin).isNull()
        assertThat(position.liquidationPrice).isNull()
    }
}
