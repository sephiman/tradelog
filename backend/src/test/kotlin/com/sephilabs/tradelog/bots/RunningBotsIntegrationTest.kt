// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.bots

import com.jayway.jsonpath.JsonPath
import com.sephilabs.tradelog.identity.AuthHttpTestBase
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

/** The running-bots endpoint end to end: real security, database and connector; a stand-in Pionex. */
class RunningBotsIntegrationTest : AuthHttpTestBase() {

    companion object {
        private val pionex: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/api/v1/bot/orders") { exchange ->
                val key = exchange.requestHeaders.getFirst("PIONEX-KEY")
                val running = exchange.requestURI.query.orEmpty().contains("status=running")
                val body = when {
                    key == "bad-key" -> """{"result": false, "code": "INVALID_APIKEY", "message": "Invalid API Key"}"""
                    running -> RUNNING_PAGE
                    else -> """{"result": true, "data": {"results": [], "nextPageToken": null}}"""
                }.toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }

        private val RUNNING_PAGE = """{"result": true, "data": {"results": [
            {"buOrderType": "future_hedge_grid", "buOrderId": "h1", "base": "BTC.PERP", "quote": "USDT",
             "status": "running", "createTime": 1760000000000, "customizeName": "BTC hedge",
             "buOrderData": {"initQuoteInvestment": "1000", "totalRealizedProfit": "42.5", "gridProfit": "40",
               "totalVolume": "85000", "totalFee": "3.2", "long": {"leverage": "5"}}},
            {"buOrderType": "futures_grid", "buOrderId": "f1", "base": "ETH.PERP", "quote": "USDT",
             "status": "running", "createTime": 1760100000000,
             "buOrderData": {"trend": "no_trend", "leverage": "3", "quoteInvestment": "500"}},
            {"buOrderType": "smart_copy", "buOrderId": "c1", "base": "SOL", "quote": "USDT",
             "status": "running", "createTime": 1760200000000, "buOrderData": {}}
        ], "nextPageToken": null}}"""

        @Suppress("unused") // called by Spring through @DynamicPropertySource
        @JvmStatic
        @DynamicPropertySource
        fun venues(registry: DynamicPropertyRegistry) {
            registry.add("app.connectors.pionex.base-url") { "http://127.0.0.1:${pionex.address.port}" }
        }
    }

    @Test
    fun `lists the profile's running grid bots with Pionex's own figures`() {
        val session = sessionOf(register(newEmail("bots-ok")))
        val profileId = createProfile(session)
        connectPionex(session, profileId, "Pionex main", apiKey = "key")

        mockMvc.perform(get("/api/profiles/$profileId/bots/running").cookie(session))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.sources").value(1))
            .andExpect(jsonPath("$.failedSources").isEmpty)
            .andExpect(jsonPath("$.bots.length()").value(2))
            .andExpect(jsonPath("$.bots[0].botId").value("h1"))
            .andExpect(jsonPath("$.bots[0].type").value("CROSS_FUTURES_GRID"))
            .andExpect(jsonPath("$.bots[0].direction").value("BOTH"))
            .andExpect(jsonPath("$.bots[0].symbol").value("BTC/USDT"))
            .andExpect(jsonPath("$.bots[0].exchange").value("Pionex"))
            .andExpect(jsonPath("$.bots[0].name").value("BTC hedge"))
            .andExpect(jsonPath("$.bots[0].profit").value("42.5"))
            .andExpect(jsonPath("$.bots[0].gridProfit").value("40"))
            .andExpect(jsonPath("$.bots[0].volume").value("85000"))
            .andExpect(jsonPath("$.bots[0].investment").value("1000"))
            .andExpect(jsonPath("$.bots[0].leverage").value("5"))
            .andExpect(jsonPath("$.bots[1].direction").value("NEUTRAL"))
            // An isolated futures grid documents no profit or volume: absent, not zero.
            .andExpect(jsonPath("$.bots[1].profit").isEmpty)
            .andExpect(jsonPath("$.bots[1].volume").isEmpty)
    }

    @Test
    fun `reports a source whose read fails instead of failing the whole request`() {
        val session = sessionOf(register(newEmail("bots-fail")))
        val profileId = createProfile(session)
        connectPionex(session, profileId, "Pionex main", apiKey = "key")
        connectPionex(session, profileId, "Pionex old key", apiKey = "bad-key")

        mockMvc.perform(get("/api/profiles/$profileId/bots/running").cookie(session))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.sources").value(2))
            .andExpect(jsonPath("$.bots.length()").value(2))
            .andExpect(jsonPath("$.failedSources[0]").value("Pionex old key"))
    }

    @Test
    fun `reports no sources for a profile without a bot venue`() {
        val session = sessionOf(register(newEmail("bots-none")))
        val profileId = createProfile(session)

        mockMvc.perform(get("/api/profiles/$profileId/bots/running").cookie(session))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.sources").value(0))
            .andExpect(jsonPath("$.bots").isEmpty)
    }

    @Test
    fun `refuses another user's profile`() {
        val owner = sessionOf(register(newEmail("bots-owner")))
        val profileId = createProfile(owner)
        val stranger = sessionOf(register(newEmail("bots-stranger")))

        val status = mockMvc.perform(get("/api/profiles/$profileId/bots/running").cookie(stranger))
            .andReturn().response.status
        assertThat(status).isIn(403, 404)
    }

    private fun createProfile(session: Cookie): String {
        val result = mockMvc.perform(
            post("/api/profiles").cookie(session).with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"kind":"BOT","name":"Bots"}"""),
        ).andExpect(status().isCreated).andReturn()
        return JsonPath.read(result.response.contentAsString, "$.id")
    }

    private fun connectPionex(session: Cookie, profileId: String, label: String, apiKey: String) {
        mockMvc.perform(
            post("/api/profiles/$profileId/data-sources").cookie(session).with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"kind":"PIONEX","label":"$label","apiKey":"$apiKey","apiSecret":"secret"}"""),
        ).andExpect(status().isCreated)
    }
}
