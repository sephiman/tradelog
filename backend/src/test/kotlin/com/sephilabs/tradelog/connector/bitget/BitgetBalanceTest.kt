// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.bitget

import com.fasterxml.jackson.databind.ObjectMapper
import com.sephilabs.tradelog.common.errors.AppException
import com.sephilabs.tradelog.config.AppProperties
import com.sephilabs.tradelog.connector.ExchangeCredentials
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress

/** A stand-in Bitget answers both generations' balance endpoints, so each connector reads its own. */
class BitgetBalanceTest {

    private val creds = ExchangeCredentials("key", "secret", "passphrase")

    private lateinit var server: HttpServer
    private var assetsAnswer = ""
    private var accountsAnswer = ""
    private var accountsQuery: String? = null

    @BeforeEach
    fun startVenue() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v3/account/assets") { respond(it, assetsAnswer) }
        server.createContext("/api/v2/mix/account/accounts") {
            accountsQuery = it.requestURI.rawQuery
            respond(it, accountsAnswer)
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

    private fun props(): AppProperties {
        val endpoint = AppProperties.ExchangeEndpoint("http://127.0.0.1:${server.address.port}")
        return AppProperties(connectors = AppProperties.Connectors(bitget = endpoint))
    }

    @Test
    fun `the unified account returns the stablecoin wallet balance excluding unrealized pnl`() {
        assetsAnswer = """{"code":"00000","msg":"success","requestTime":1746687063471,"data":{
            "accountEquity":"1015.2","usdtEquity":"1015.2","btcEquity":"0.0103","unrealisedPnl":"12.5",
            "usdtUnrealisedPnl":"12.5","btcUnrealizedPnl":"0.0001","effEquity":"1000","mmr":"3","imr":"20",
            "mgnRatio":"0.003","positionMgnRatio":"0.003","positionValue":"200","leverage":"1","assets":[
              {"coin":"USDT","equity":"962.5","usdValue":"962.4","balance":"950","balanceOriginal":"950","available":"930",
               "debt":"0","locked":"0","bonus":"0","interestBase":"0"},
              {"coin":"USDC","equity":"48","usdValue":"48","balance":"48","balanceOriginal":"48","available":"48",
               "debt":"0","locked":"0","bonus":"0","interestBase":"0"},
              {"coin":"BGB","equity":"1.15","usdValue":"4.94","balance":"1.15","balanceOriginal":"1.15","available":"1.15",
               "debt":"0","locked":"0","bonus":"0","interestBase":"0"}]}}"""

        assertThat(BitgetConnector(props(), ObjectMapper()).fetchBalance(creds)).isEqualByComparingTo("998")
    }

    @Test
    fun `the unified account holding no stablecoin has a zero balance`() {
        assetsAnswer = """{"code":"00000","msg":"success","data":{"accountEquity":"4.94","unrealisedPnl":"0","assets":[
            {"coin":"BGB","equity":"1.15","usdValue":"4.94","balance":"1.15","available":"1.15"}]}}"""

        assertThat(BitgetConnector(props(), ObjectMapper()).fetchBalance(creds)).isEqualByComparingTo("0")
    }

    @Test
    fun `the classic account returns usdt-futures equity minus its unrealized pnl`() {
        accountsAnswer = """{"code":"00000","msg":"success","requestTime":1700625127294,"data":[
            {"marginCoin":"USDT","locked":"0","available":"900","crossedMaxAvailable":"900","isolatedMaxAvailable":"900",
             "maxTransferOut":"880","accountEquity":"1012.5","usdtEquity":"1012.5","btcEquity":"0.0102",
             "crossedRiskRate":"0.01","unrealizedPL":"12.5","coupon":"0","crossedUnrealizedPL":"10","isolatedUnrealizedPL":"2.5"}]}"""

        assertThat(BitgetClassicConnector(props(), ObjectMapper()).fetchBalance(creds)).isEqualByComparingTo("1000")
        assertThat(accountsQuery).isEqualTo("productType=USDT-FUTURES")
    }

    @Test
    fun `a classic reply without an account list is reported as unavailable rather than zero`() {
        accountsAnswer = """{"code":"00000","msg":"success","data":null}"""

        assertThatThrownBy { BitgetClassicConnector(props(), ObjectMapper()).fetchBalance(creds) }
            .isInstanceOfSatisfying(AppException::class.java) { assertThat(it.code).isEqualTo("BALANCE_UNAVAILABLE") }
    }
}
