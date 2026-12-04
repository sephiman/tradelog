// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.bybit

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
import java.time.Instant

/** A stand-in Bybit answers the wallet-balance and position-list endpoints in the documented shape. */
class BybitConnectorTest {

    private val creds = ExchangeCredentials("key", "secret")
    private lateinit var server: HttpServer
    private var walletQuery: String? = null
    private var coins = ""
    private val positionQueries = mutableListOf<String>()
    private var positionsBySettleCoin = mapOf<String, String>()

    @BeforeEach
    fun startVenue() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v5/account/wallet-balance") { exchange ->
            walletQuery = exchange.requestURI.query
            val body = """{"retCode":0,"retMsg":"OK","result":{"list":[{"accountType":"UNIFIED",
                "totalEquity":"1290","totalWalletBalance":"1300","totalPerpUPL":"-10","coin":[$coins]}]},
                "retExtInfo":{},"time":1690872862481}"""
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.createContext("/v5/position/list") { exchange ->
            val query = exchange.requestURI.query
            positionQueries += query
            val settleCoin = query.split('&').first { it.startsWith("settleCoin=") }.substringAfter('=')
            val body = """{"retCode":0,"retMsg":"OK","result":{"category":"linear","nextPageCursor":"",
                "list":[${positionsBySettleCoin[settleCoin].orEmpty()}]},"retExtInfo":{},"time":1697684980172}"""
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @AfterEach
    fun stopVenue() = server.stop(0)

    private fun connector(): BybitConnector {
        val endpoint = AppProperties.ExchangeEndpoint("http://127.0.0.1:${server.address.port}")
        return BybitConnector(AppProperties(connectors = AppProperties.Connectors(bybit = endpoint)), ObjectMapper())
    }

    private fun coin(coin: String, wallet: String, upl: String, spotBorrow: String = "0") =
        """{"coin":"$coin","equity":"${wallet.toBigDecimal() + upl.toBigDecimal()}","walletBalance":"$wallet",
            "unrealisedPnl":"$upl","spotBorrow":"$spotBorrow","borrowAmount":"0","locked":"0","usdValue":"$wallet",
            "marginCollateral":true,"collateralSwitch":true}"""

    @Test
    fun `returns the USDT and USDC wallet balance excluding unrealized pnl and spot borrowing`() {
        coins = "${coin("USDT", "1000.25", "-12.5", spotBorrow = "50")},${coin("USDC", "250", "3")}"

        assertThat(connector().fetchBalance(creds)).isEqualByComparingTo("1200.25")
        assertThat(walletQuery).contains("accountType=UNIFIED").contains("coin=USDT,USDC")
    }

    @Test
    fun `fails as unavailable when the wallet holds no stablecoin row`() {
        coins = ""

        assertThatThrownBy { connector().fetchBalance(creds) }
            .isInstanceOf(AppException::class.java)
            .hasFieldOrPropertyWithValue("code", "BALANCE_UNAVAILABLE")
    }

    private fun position(
        symbol: String,
        side: String,
        size: String,
        leverage: String = "10",
        positionIM: String = "100",
        liqPrice: String = "",
        openTime: String = "0",
    ) = """{"positionIdx":0,"riskId":1,"riskLimitValue":"2000000","symbol":"$symbol","side":"$side","size":"$size",
        "avgPrice":"60000","positionValue":"6000","tradeMode":0,"autoAddMargin":0,"positionStatus":"Normal",
        "leverage":"$leverage","markPrice":"60500","liqPrice":"$liqPrice","bustPrice":"","positionIM":"$positionIM",
        "positionMM":"30","positionBalance":"0","takeProfit":"0","stopLoss":"0","trailingStop":"0",
        "sessionAvgPrice":"","unrealisedPnl":"50","curRealisedPnl":"-3.6","cumRealisedPnl":"120",
        "adlRankIndicator":2,"createdTime":"1676538056258","updatedTime":"1697673600012","openTime":"$openTime",
        "seq":4688002127,"isReduceOnly":false}"""

    @Test
    fun `lists open USDT and USDC linear positions as long and short in base units`() {
        positionsBySettleCoin = mapOf(
            "USDT" to position("BTCUSDT", "Buy", "0.1", liqPrice = "54000.5", openTime = "1697673600000"),
            "USDC" to position("ETHUSDC", "Sell", "2.5"),
        )

        val positions = connector().fetchOpenPositions(creds)

        assertThat(positionQueries).hasSize(2).allMatch { it.contains("category=linear") }
        assertThat(positions).hasSize(2)
        val long = positions.first { it.side == PositionSide.LONG }
        assertThat(long.symbol).isEqualTo(Symbol("BTC", "USDT"))
        assertThat(long.qty).isEqualByComparingTo("0.1")
        assertThat(long.entryPrice).isEqualByComparingTo("60000")
        assertThat(long.markPrice).isEqualByComparingTo("60500")
        assertThat(long.unrealizedPnl).isEqualByComparingTo("50")
        assertThat(long.leverage).isEqualByComparingTo("10")
        assertThat(long.margin).isEqualByComparingTo("100")
        assertThat(long.liquidationPrice).isEqualByComparingTo("54000.5")
        assertThat(long.openedAt).isEqualTo(Instant.ofEpochMilli(1697673600000))
        assertThat(long.currency).isEqualTo("USDT")
        val short = positions.first { it.side == PositionSide.SHORT }
        assertThat(short.qty).isEqualByComparingTo("2.5")
        assertThat(short.currency).isEqualTo("USDC")
    }

    @Test
    fun `skips empty position rows`() {
        positionsBySettleCoin = mapOf("USDT" to "${position("BTCUSDT", "", "0")},${position("SOLUSDT", "Buy", "3")}")

        val positions = connector().fetchOpenPositions(creds)

        assertThat(positions.map { it.symbol }).containsExactly(Symbol("SOL", "USDT"))
    }

    @Test
    fun `reports fields bybit leaves blank as null rather than zero`() {
        // Portfolio margin blanks leverage, initial margin and liquidation price; openTime 0 means unknown.
        positionsBySettleCoin = mapOf("USDT" to position("BTCUSDT", "Sell", "0.2", leverage = "", positionIM = ""))

        val short = connector().fetchOpenPositions(creds).single()

        assertThat(short.side).isEqualTo(PositionSide.SHORT)
        assertThat(short.leverage).isNull()
        assertThat(short.margin).isNull()
        assertThat(short.liquidationPrice).isNull()
        assertThat(short.openedAt).isNull()
    }
}
