// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.pionex

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.sephilabs.tradelog.common.errors.AppException
import com.sephilabs.tradelog.config.AppProperties
import com.sephilabs.tradelog.connector.BalanceConnector
import com.sephilabs.tradelog.connector.ClosedPositionConnector
import com.sephilabs.tradelog.connector.ExchangeCredentials
import com.sephilabs.tradelog.connector.ExchangeSign
import com.sephilabs.tradelog.connector.dec
import com.sephilabs.tradelog.connector.text
import java.math.BigDecimal
import java.time.Instant
import java.util.SortedMap

/** Signing, envelope and wallet shared by the Pionex bot and manual-futures sources: one key serves both. */
abstract class PionexRestConnector(
    props: AppProperties,
    mapper: ObjectMapper,
) : ClosedPositionConnector(props.connectors.pionex, mapper, props), BalanceConnector {

    // 10 requests per second per account, shared by every private endpoint.
    override val pacingMs = 150L
    override val rateLimitCodes = setOf("RATE_LIMIT", "TOO_MANY_REQUESTS")
    override val authCodes = setOf("APIKEY_LOST", "SIGNATURE_LOST", "INVALID_APIKEY", "INVALID_SIGNATURE", "APIKEY_EXPIRED")
    override val permissionCodes = setOf("PERMISSION_DENIED", "IP_NOT_WHITELISTED")

    override fun authorize(
        creds: ExchangeCredentials,
        method: String,
        path: String,
        query: SortedMap<String, String>,
    ): Auth {
        query["timestamp"] = Instant.now().toEpochMilli().toString()
        return Auth(
            headers = mapOf(
                "PIONEX-KEY" to creds.apiKey,
                "PIONEX-SIGNATURE" to ExchangeSign.hmacSha256Hex(creds.apiSecret, signingString(method, path, query)),
            ),
        )
    }

    override fun checkEnvelope(root: JsonNode, path: String) {
        if (root.path("result").asBoolean(true)) return
        failEnvelope(path, root.text(FIELD_CODE) ?: "UNKNOWN", root.path("message").asText(""))
    }

    /** The whole Pionex wallet valued in USDT: bot account plus trading account. */
    override fun fetchBalance(credentials: ExchangeCredentials): BigDecimal =
        parseBalance(getJson(credentials, PATH_WALLET))

    internal fun parseBalance(root: JsonNode): BigDecimal {
        val data = root.path("data")
        data.dec(FIELD_TOTAL_USDT)?.let { return it }
        val parts = listOfNotNull(data.path("botAccount").dec(FIELD_TOTAL_USDT), data.path("traderAccount").dec(FIELD_TOTAL_USDT))
        if (parts.isEmpty()) throw AppException.badRequest("BALANCE_UNAVAILABLE", detail = "$venue wallet reports no USDT total")
        return parts.fold(BigDecimal.ZERO, BigDecimal::add)
    }

    internal companion object {
        /** Pionex signs `METHOD` + path + `?` + the sorted, unencoded query (timestamp included); GETs have no body. */
        fun signingString(method: String, path: String, query: Map<String, String>): String =
            method + path + "?" + query.entries.joinToString("&") { "${it.key}=${it.value}" }

        const val PATH_WALLET = "/api/v1/wallet/balancesFull"
        val FIELD_CODE = listOf("code")
        val FIELD_TOTAL_USDT = listOf("totalInUsdt")
    }
}
