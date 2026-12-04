// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.bitget

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.sephilabs.tradelog.config.AppProperties
import com.sephilabs.tradelog.connector.ExchangeCredentials
import com.sephilabs.tradelog.connector.dec
import com.sephilabs.tradelog.datasource.SourceKind
import org.springframework.stereotype.Component
import java.math.BigDecimal

/** Bitget on the Unified Trading Account (v3) API; classic accounts use [BitgetClassicConnector]. */
@Component
class BitgetConnector(
    props: AppProperties,
    mapper: ObjectMapper,
) : BitgetPositionConnector(props.connectors.bitget, mapper, props) {

    override val kind = SourceKind.BITGET

    override val historyPath = "/api/v3/position/history-position"
    override val productParam = "category"
    override val cursorParam = "cursor"
    override val openPositionsPath = "/api/v3/position/current-position"

    override fun fetchBalance(credentials: ExchangeCredentials): BigDecimal =
        parseBalance(getJson(credentials, PATH_ASSETS))

    /** Test seam: a coin's `balance` excludes unrealized PnL (equity = balance + frozen margin + uPnL). */
    internal fun parseBalance(root: JsonNode): BigDecimal =
        sumStablecoins(root.path("data").path("assets").takeIf { it.isArray }?.toList(), FIELD_COIN) { it.dec("balance") }

    private companion object {
        const val PATH_ASSETS = "/api/v3/account/assets" // lists non-zero coins only
        val FIELD_COIN = listOf("coin")
    }
}
