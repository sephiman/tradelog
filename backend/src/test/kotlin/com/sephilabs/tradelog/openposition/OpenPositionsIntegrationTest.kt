// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.openposition

import com.jayway.jsonpath.JsonPath
import com.sephilabs.tradelog.identity.AuthHttpTestBase
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import jakarta.servlet.http.Cookie
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.net.InetSocketAddress

/** The open-positions endpoint end to end: real security, database and connectors; stand-in Binance and Bybit. */
class OpenPositionsIntegrationTest : AuthHttpTestBase() {

    companion object {
        private fun HttpExchange.answer(body: String) {
            val bytes = body.toByteArray()
            sendResponseHeaders(200, bytes.size.toLong())
            responseBody.use { it.write(bytes) }
        }

        private val venues: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/fapi/v3/positionRisk") { exchange ->
                exchange.answer(
                    """[
                    {"symbol":"BTCUSDT","positionSide":"BOTH","positionAmt":"0.010","entryPrice":"95000","markPrice":"96000",
                     "unRealizedProfit":"10.0","liquidationPrice":"86000","positionInitialMargin":"96","marginAsset":"USDT"},
                    {"symbol":"ETHUSDT","positionSide":"BOTH","positionAmt":"-0.5","entryPrice":"3500","markPrice":"3450",
                     "unRealizedProfit":"25","liquidationPrice":"0","positionInitialMargin":"172.5","marginAsset":"USDT"},
                    {"symbol":"SOLUSDT","positionSide":"BOTH","positionAmt":"0","entryPrice":"0","markPrice":"150",
                     "unRealizedProfit":"0","liquidationPrice":"0","positionInitialMargin":"0","marginAsset":"USDT"}
                    ]""",
                )
            }
            createContext("/fapi/v1/symbolConfig") { exchange ->
                exchange.answer("""[{"symbol":"BTCUSDT","leverage":10},{"symbol":"ETHUSDT","leverage":20}]""")
            }
            // Bybit rejects the key: that source fails, the Binance one still shows.
            createContext("/v5/position/list") { exchange ->
                exchange.answer("""{"retCode":10003,"retMsg":"API key is invalid.","result":{}}""")
            }
            start()
        }

        @Suppress("unused") // called by Spring through @DynamicPropertySource
        @JvmStatic
        @DynamicPropertySource
        fun urls(registry: DynamicPropertyRegistry) {
            val url = "http://127.0.0.1:${venues.address.port}"
            registry.add("app.connectors.binance.base-url") { url }
            registry.add("app.connectors.bybit.base-url") { url }
        }
    }

    @Test
    fun `lists the open futures positions each exchange reports, skipping flat ones`() {
        val session = sessionOf(register(newEmail("open-ok")))
        val profileId = createProfile(session)
        connect(session, profileId, "BINANCE_FUTURES", "Binance main")

        mockMvc.perform(get("/api/profiles/$profileId/open-positions").cookie(session))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.sources").value(1))
            .andExpect(jsonPath("$.failedSources").isEmpty)
            .andExpect(jsonPath("$.positions.length()").value(2))
            .andExpect(jsonPath("$.positions[0].symbol").value("BTC/USDT"))
            .andExpect(jsonPath("$.positions[0].exchange").value("Binance"))
            .andExpect(jsonPath("$.positions[0].side").value("LONG"))
            .andExpect(jsonPath("$.positions[0].qty").value("0.010"))
            .andExpect(jsonPath("$.positions[0].unrealizedPnl").value("10.0"))
            .andExpect(jsonPath("$.positions[0].leverage").value("10"))
            .andExpect(jsonPath("$.positions[1].symbol").value("ETH/USDT"))
            .andExpect(jsonPath("$.positions[1].side").value("SHORT"))
            .andExpect(jsonPath("$.positions[1].qty").value("0.5"))
            // A zero liquidation price means "none reported": absent, not zero.
            .andExpect(jsonPath("$.positions[1].liquidationPrice").isEmpty)
    }

    @Test
    fun `reports a source whose read fails instead of failing the whole request`() {
        val session = sessionOf(register(newEmail("open-fail")))
        val profileId = createProfile(session)
        connect(session, profileId, "BINANCE_FUTURES", "Binance main")
        connect(session, profileId, "BYBIT", "Bybit old key")

        mockMvc.perform(get("/api/profiles/$profileId/open-positions").cookie(session))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.sources").value(2))
            .andExpect(jsonPath("$.positions.length()").value(2))
            .andExpect(jsonPath("$.failedSources[0]").value("Bybit old key"))
    }

    @Test
    fun `reports no sources when no venue can report open positions`() {
        val session = sessionOf(register(newEmail("open-none")))
        val profileId = createProfile(session)
        connect(session, profileId, "KRAKEN_SPOT", "Kraken spot")

        mockMvc.perform(get("/api/profiles/$profileId/open-positions").cookie(session))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.sources").value(0))
            .andExpect(jsonPath("$.positions").isEmpty)
    }

    @Test
    fun `refuses another user's profile`() {
        val owner = sessionOf(register(newEmail("open-owner")))
        val profileId = createProfile(owner)
        val stranger = sessionOf(register(newEmail("open-stranger")))

        val status = mockMvc.perform(get("/api/profiles/$profileId/open-positions").cookie(stranger))
            .andReturn().response.status
        assertThat(status).isIn(403, 404)
    }

    private fun createProfile(session: Cookie): String {
        val result = mockMvc.perform(
            post("/api/profiles").cookie(session).with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"kind":"PERSONAL","name":"Main"}"""),
        ).andExpect(status().isCreated).andReturn()
        return JsonPath.read(result.response.contentAsString, "$.id")
    }

    private fun connect(session: Cookie, profileId: String, kind: String, label: String) {
        mockMvc.perform(
            post("/api/profiles/$profileId/data-sources").cookie(session).with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"kind":"$kind","label":"$label","apiKey":"key","apiSecret":"secret"}"""),
        ).andExpect(status().isCreated)
    }
}
