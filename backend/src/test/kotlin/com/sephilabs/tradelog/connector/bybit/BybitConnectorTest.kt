// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.bybit

import com.fasterxml.jackson.databind.ObjectMapper
import com.sephilabs.tradelog.common.errors.AppException
import com.sephilabs.tradelog.config.AppProperties
import com.sephilabs.tradelog.connector.ExchangeCredentials
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress

/** A stand-in Bybit answers the unified wallet-balance endpoint in the documented shape. */
class BybitConnectorTest {

    private val creds = ExchangeCredentials("key", "secret")
    private lateinit var server: HttpServer
    private var walletQuery: String? = null
    private var coins = ""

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
}
