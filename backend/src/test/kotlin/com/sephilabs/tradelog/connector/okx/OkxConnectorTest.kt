// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.okx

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
import java.time.Instant

/** A stand-in OKX answers the balance, positions and instruments endpoints in the documented shape. */
class OkxConnectorTest {

    private val creds = ExchangeCredentials("key", "secret", "passphrase")
    private lateinit var server: HttpServer
    private var details = ""
    private var positions = ""
    private var positionsQuery: String? = null

    @BeforeEach
    fun startVenue() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v5/account/balance") { exchange ->
            val body = """{"code":"0","msg":"","data":[{"totalEq":"5000","upl":"-7.5","uTime":"1705474164160",
                "details":[$details]}]}"""
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.createContext("/api/v5/account/positions") { exchange ->
            positionsQuery = exchange.requestURI.query
            respond(exchange, """{"code":"0","msg":"","data":[$positions]}""")
        }
        server.createContext("/api/v5/public/instruments") { exchange ->
            respond(
                exchange,
                """{"code":"0","msg":"","data":[
                    {"instType":"SWAP","instId":"BTC-USDT-SWAP","ctVal":"0.01","ctValCcy":"BTC","settleCcy":"USDT"},
                    {"instType":"SWAP","instId":"ETH-USDT-SWAP","ctVal":"0.1","ctValCcy":"ETH","settleCcy":"USDT"}]}""",
            )
        }
        server.start()
    }

    private fun respond(exchange: HttpExchange, body: String) {
        val bytes = body.toByteArray()
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    @AfterEach
    fun stopVenue() = server.stop(0)

    private fun connector(): OkxConnector {
        val endpoint = AppProperties.ExchangeEndpoint("http://127.0.0.1:${server.address.port}")
        return OkxConnector(AppProperties(connectors = AppProperties.Connectors(okx = endpoint)), ObjectMapper())
    }

    private fun detail(ccy: String, cashBal: String, upl: String) =
        """{"ccy":"$ccy","cashBal":"$cashBal","eq":"${cashBal.toBigDecimal() + upl.toBigDecimal()}","upl":"$upl",
            "availBal":"$cashBal","frozenBal":"0","disEq":"$cashBal","uTime":"1705449605015"}"""

    @Test
    fun `returns the USDT and USDC cash balance excluding unrealized pnl`() {
        details = "${detail("USDT", "4850.43", "-7.54")},${detail("USDC", "100", "2")}"

        assertThat(connector().fetchBalance(creds)).isEqualByComparingTo("4950.43")
    }

    @Test
    fun `fails as unavailable when the account reports no stablecoin detail`() {
        details = ""

        assertThatThrownBy { connector().fetchBalance(creds) }
            .isInstanceOf(AppException::class.java)
            .hasFieldOrPropertyWithValue("code", "BALANCE_UNAVAILABLE")
    }

    private fun position(
        instId: String,
        posSide: String,
        pos: String,
        mgnMode: String = "cross",
        imr: String = "120.5",
        margin: String = "",
        liqPx: String = "",
        lever: String = "5",
    ) = """{"adl":"1","availPos":"","avgPx":"60000","cTime":"1700000000000","ccy":"USDT","deltaBS":"","deltaPA":"",
        "gammaBS":"","gammaPA":"","imr":"$imr","instId":"$instId","instType":"SWAP","interest":"","idxPx":"60490",
        "last":"60510","usdPx":"","bePx":"60030","lever":"$lever","liab":"","liabCcy":"","liqPx":"$liqPx",
        "markPx":"60500","margin":"$margin","mgnMode":"$mgnMode","mgnRatio":"30.5","mmr":"6","notionalUsd":"6050",
        "optVal":"","pendingCloseOrdLiabVal":"","pos":"$pos","baseBorrowed":"","baseInterest":"","quoteBorrowed":"",
        "quoteInterest":"","posCcy":"","posId":"1","posSide":"$posSide","spotInUseAmt":"","spotInUseCcy":"",
        "clSpotInUseAmt":"","maxSpotInUseAmt":"","bizRefId":"","bizRefType":"","thetaBS":"","thetaPA":"",
        "tradeId":"7","uTime":"1700000100000","upl":"50","uplLastPx":"51","uplRatio":"0.4","uplRatioLastPx":"0.41",
        "vegaBS":"","vegaPA":"","realizedPnl":"-1.2","pnl":"0","fee":"-1.2","fundingFee":"0","liqPenalty":"0",
        "closeOrderAlgo":[]}"""

    @Test
    fun `lists open swap positions scaled from contracts into base units`() {
        positions = "${position("BTC-USDT-SWAP", "long", "10", liqPx = "48000")}," +
            position("ETH-USDT-SWAP", "short", "30", mgnMode = "isolated", imr = "", margin = "75")

        val open = connector().fetchOpenPositions(creds)

        assertThat(positionsQuery).isEqualTo("instType=SWAP")
        val long = open.first { it.side == PositionSide.LONG }
        assertThat(long.symbol).isEqualTo(Symbol("BTC", "USDT"))
        assertThat(long.qty).isEqualByComparingTo("0.1")
        assertThat(long.entryPrice).isEqualByComparingTo("60000")
        assertThat(long.markPrice).isEqualByComparingTo("60500")
        assertThat(long.unrealizedPnl).isEqualByComparingTo("50")
        assertThat(long.leverage).isEqualByComparingTo("5")
        assertThat(long.margin).isEqualByComparingTo("120.5")
        assertThat(long.liquidationPrice).isEqualByComparingTo("48000")
        assertThat(long.openedAt).isEqualTo(Instant.ofEpochMilli(1700000000000))
        assertThat(long.currency).isEqualTo("USDT")
        val short = open.first { it.side == PositionSide.SHORT }
        assertThat(short.qty).isEqualByComparingTo("3")
        assertThat(short.margin).isEqualByComparingTo("75")
    }

    @Test
    fun `reads direction from the sign of pos in net mode`() {
        positions = position("BTC-USDT-SWAP", "net", "-4")

        val short = connector().fetchOpenPositions(creds).single()

        assertThat(short.side).isEqualTo(PositionSide.SHORT)
        assertThat(short.qty).isEqualByComparingTo("0.04")
    }

    @Test
    fun `skips zero-size rows and inverse swaps`() {
        positions = "${position("BTC-USDT-SWAP", "net", "0")},${position("BTC-USD-SWAP", "net", "100")}," +
            position("ETH-USDT-SWAP", "long", "1")

        val open = connector().fetchOpenPositions(creds)

        assertThat(open.map { it.symbol }).containsExactly(Symbol("ETH", "USDT"))
    }

    @Test
    fun `reports blank liquidation price and leverage as null rather than zero`() {
        positions = position("BTC-USDT-SWAP", "long", "1", liqPx = "", lever = "")

        val long = connector().fetchOpenPositions(creds).single()

        assertThat(long.liquidationPrice).isNull()
        assertThat(long.leverage).isNull()
    }
}
