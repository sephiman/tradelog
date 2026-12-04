// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.bitget

import com.fasterxml.jackson.databind.ObjectMapper
import com.sephilabs.tradelog.config.AppProperties
import com.sephilabs.tradelog.connector.ExchangeCredentials
import com.sephilabs.tradelog.connector.Symbol
import com.sephilabs.tradelog.position.PositionSide
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.time.Instant

/** A stand-in Bitget answers both generations' open-position endpoints per product type. */
class BitgetOpenPositionsTest {

    private val creds = ExchangeCredentials("key", "secret", "passphrase")
    private val empty = """{"code":"00000","msg":"success","data":[]}"""

    private lateinit var server: HttpServer
    private var utaAnswers: Map<String, String> = emptyMap()
    private var classicAnswers: Map<String, String> = emptyMap()
    private val classicQueries = mutableListOf<String>()

    @BeforeEach
    fun startVenue() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v3/position/current-position") {
            respond(it, utaAnswers[param(it, "category")] ?: empty)
        }
        server.createContext("/api/v2/mix/position/all-position") {
            classicQueries += it.requestURI.rawQuery
            respond(it, classicAnswers[param(it, "productType")] ?: empty)
        }
        server.start()
    }

    private fun param(exchange: HttpExchange, name: String): String? =
        exchange.requestURI.rawQuery.split('&').map { it.split('=', limit = 2) }.firstOrNull { it[0] == name }?.getOrNull(1)

    private fun respond(exchange: HttpExchange, body: String) {
        val bytes = body.toByteArray()
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    @AfterEach
    fun stopVenue() = server.stop(0)

    private fun props(): AppProperties {
        val endpoint = AppProperties.ExchangeEndpoint("http://127.0.0.1:${server.address.port}")
        return AppProperties(connectors = AppProperties.Connectors(bitget = endpoint))
    }

    @Test
    fun `the unified account maps a usdt long and a usdc short and skips flat rows`() {
        utaAnswers = mapOf(
            "USDT-FUTURES" to """{"code":"00000","msg":"success","requestTime":1750929905423,"data":{"list":[
                {"category":"USDT-FUTURES","symbol":"BTCUSDT","marginCoin":"USDT","holdMode":"hedge_mode","posSide":"long",
                 "marginMode":"crossed","positionBalance":"5.435199","available":"0.001","frozen":"0","total":"0.001",
                 "leverage":"20","curRealisedPnl":"0","avgPrice":"107410.3","positionStatus":"normal","unrealisedPnl":"0.0047",
                 "liquidationPrice":"95000.5","mmr":"0.004","profitRate":"0.0008","markPrice":"107415.3","breakEvenPrice":"107539.2",
                 "totalFunding":"0","openFeeTotal":"-0.06444618","closeFeeTotal":"0","createdTime":"1750495670699","updatedTime":"1750929883465"},
                {"category":"USDT-FUTURES","symbol":"ETHUSDT","marginCoin":"USDT","posSide":"long","total":"0","avgPrice":"0",
                 "leverage":"10","unrealisedPnl":"0","liquidationPrice":"0","markPrice":"2500","createdTime":"1750495670699"}]}}""",
            "USDC-FUTURES" to """{"code":"00000","msg":"success","data":{"list":[
                {"category":"USDC-FUTURES","symbol":"BTCPERP","marginCoin":"USDC","holdMode":"hedge_mode","posSide":"short",
                 "marginMode":"isolated","total":"0.5","avgPrice":"100000","liquidationPrice":"0"}]}}""",
        )

        val positions = BitgetConnector(props(), ObjectMapper()).fetchOpenPositions(creds)

        assertThat(positions).hasSize(2)
        val long = positions.first { it.side == PositionSide.LONG }
        assertThat(long.symbol).isEqualTo(Symbol("BTC", "USDT"))
        assertThat(long.qty).isEqualByComparingTo("0.001")
        assertThat(long.entryPrice).isEqualByComparingTo("107410.3")
        assertThat(long.markPrice).isEqualByComparingTo("107415.3")
        assertThat(long.unrealizedPnl).isEqualByComparingTo("0.0047")
        assertThat(long.leverage).isEqualByComparingTo("20")
        assertThat(long.margin).isEqualByComparingTo("5.435199")
        assertThat(long.liquidationPrice).isEqualByComparingTo("95000.5")
        assertThat(long.openedAt).isEqualTo(Instant.ofEpochMilli(1750495670699))
        assertThat(long.currency).isEqualTo("USDT")

        val short = positions.first { it.side == PositionSide.SHORT }
        assertThat(short.symbol).isEqualTo(Symbol("BTC", "USDC"))
        assertThat(short.qty).isEqualByComparingTo("0.5")
        assertThat(short.currency).isEqualTo("USDC")
        assertThat(short.markPrice).isNull()
        assertThat(short.unrealizedPnl).isNull()
        assertThat(short.leverage).isNull()
        assertThat(short.margin).isNull()
        assertThat(short.liquidationPrice).isNull()
        assertThat(short.openedAt).isNull()
    }

    @Test
    fun `the classic account asks each product with its margin coin and maps hedge-mode sides`() {
        classicAnswers = mapOf(
            "USDT-FUTURES" to """{"code":"00000","msg":"success","requestTime":1700807810221,"data":[
                {"marginCoin":"USDT","symbol":"BTCUSDT","holdSide":"long","openDelegateSize":"0","marginSize":"3.73555",
                 "available":"0.002","locked":"0","total":"0.002","leverage":"20","achievedProfits":"0","openPriceAvg":"37355.5",
                 "marginMode":"crossed","posMode":"hedge_mode","unrealizedPL":"0.03","liquidationPrice":"31725.023602417",
                 "keepMarginRate":"0.004","markPrice":"37370.5","marginRatio":"0.029550120396","cTime":"1700807507275"},
                {"marginCoin":"USDT","symbol":"SOLUSDT","holdSide":"short","marginSize":"10","total":"3","leverage":"5",
                 "openPriceAvg":"150","marginMode":"isolated","posMode":"hedge_mode","unrealizedPL":"-1.5",
                 "liquidationPrice":"0","markPrice":"150.5","cTime":"1700807507275"},
                {"marginCoin":"USDT","symbol":"ETHUSDT","holdSide":"long","marginSize":"0","total":"0","leverage":"10",
                 "openPriceAvg":"0","unrealizedPL":"0","liquidationPrice":"0","markPrice":"2000","cTime":"1700807507275"}]}""",
        )

        val positions = BitgetClassicConnector(props(), ObjectMapper()).fetchOpenPositions(creds)

        assertThat(classicQueries).containsExactlyInAnyOrder(
            "marginCoin=USDT&productType=USDT-FUTURES",
            "marginCoin=USDC&productType=USDC-FUTURES",
        )
        assertThat(positions.map { it.symbol.base to it.side })
            .containsExactlyInAnyOrder("BTC" to PositionSide.LONG, "SOL" to PositionSide.SHORT)
        val long = positions.first { it.symbol.base == "BTC" }
        assertThat(long.qty).isEqualByComparingTo("0.002")
        assertThat(long.entryPrice).isEqualByComparingTo("37355.5")
        assertThat(long.margin).isEqualByComparingTo("3.73555")
        assertThat(long.unrealizedPnl).isEqualByComparingTo("0.03")
        assertThat(long.openedAt).isEqualTo(Instant.ofEpochMilli(1700807507275))
        val short = positions.first { it.symbol.base == "SOL" }
        assertThat(short.qty).isEqualByComparingTo("3")
        assertThat(short.unrealizedPnl).isEqualByComparingTo("-1.5")
        assertThat(short.liquidationPrice).isNull()
        assertThat(short.currency).isEqualTo("USDT")
    }
}
