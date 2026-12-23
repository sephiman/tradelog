// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.kraken

import com.fasterxml.jackson.databind.ObjectMapper
import com.sephilabs.tradelog.config.AppProperties
import com.sephilabs.tradelog.connector.ExchangeCredentials
import com.sephilabs.tradelog.connector.ExchangeSign
import com.sephilabs.tradelog.connector.SyncCursor
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

/** A stand-in Kraken spot serves `TradesHistory` over cursor pages. */
class KrakenSpotPagingTest {

    private val secret = "c2VjcmV0"
    private val requests = CopyOnWriteArrayList<Map<String, String>>()
    private val signaturesValid = CopyOnWriteArrayList<Boolean>()
    private lateinit var server: HttpServer

    @BeforeEach
    fun startVenue() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/0/public/AssetPairs") { respond(it, """{"error":[],"result":{}}""") }
        server.createContext(PATH) { exchange ->
            val body = exchange.requestBody.readAllBytes().decodeToString()
            val form = body.split('&').associate {
                it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8)
            }
            requests += form
            val message = PATH.toByteArray() + ExchangeSign.sha256(form["nonce"] + body)
            val expected = Base64.getEncoder()
                .encodeToString(ExchangeSign.hmacSha512(Base64.getDecoder().decode(secret), message))
            signaturesValid += exchange.requestHeaders.getFirst("API-Sign") == expected
            respond(exchange, answers.getOrElse(requests.size - 1) { WINDOW_REFUSED })
        }
        server.start()
    }

    @AfterEach
    fun stopVenue() = server.stop(0)

    private fun respond(exchange: HttpExchange, body: String) {
        val bytes = body.toByteArray()
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    /** The refusal after these ends the walk at the second window, keeping the test to one window. */
    private val answers = listOf(
        """{"error":[],"result":{"count":0,"cursor":{"next":"$CURSOR"},"trades":{
            "T2":{"pair":"SOLUSDT","time":1700003600,"type":"sell","price":"120","vol":"1","fee":"0.1"}}}}""",
        """{"error":[],"result":{"count":0,"cursor":null,"trades":{
            "T1":{"pair":"SOLUSDT","time":1700000000,"type":"buy","price":"100","vol":"1","fee":"0.1"}}}}""",
    )

    @Test
    fun `follows the cursor to the last page and signs the body as sent`() {
        val endpoint = AppProperties.ExchangeEndpoint("http://127.0.0.1:${server.address.port}")
        val connector = KrakenSpotConnector(
            AppProperties(connectors = AppProperties.Connectors(krakenSpot = endpoint)),
            ObjectMapper(),
        )

        val batch = connector.fetchClosedPositions(ExchangeCredentials("key", secret), SyncCursor(), null)

        // The buy is only on page two, so the position closes only if both pages were read.
        assertThat(batch.records.single().realizedPnl).isEqualByComparingTo("20")

        assertThat(requests).hasSize(3).allSatisfy {
            assertThat(it).containsEntry("with_cursor", "true").doesNotContainKey("ofs")
        }
        assertThat(requests.map { it["cursor"] }).containsExactly(null, CURSOR, null)
        assertThat(requests[1]["start"]).isEqualTo(requests[0]["start"])
        assertThat(requests[1]["end"]).isEqualTo(requests[0]["end"])
        assertThat(requests[2]["end"]).isEqualTo(requests[0]["start"])
        assertThat(signaturesValid).containsOnly(true)
    }

    private companion object {
        const val PATH = "/0/private/TradesHistory"
        const val CURSOR = "ab+c/d=="
        const val WINDOW_REFUSED = """{"error":["EGeneral:Invalid arguments"]}"""
    }
}
