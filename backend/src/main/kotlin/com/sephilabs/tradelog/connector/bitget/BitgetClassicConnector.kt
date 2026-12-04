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

/** Bitget on the pre-UTA classic (v2) API. Its keys and [BitgetConnector]'s are not interchangeable. */
@Component
class BitgetClassicConnector(
    props: AppProperties,
    mapper: ObjectMapper,
) : BitgetPositionConnector(props.connectors.bitget, mapper, props) {

    override val kind = SourceKind.BITGET_CLASSIC

    override val historyPath = "/api/v2/mix/position/history-position"
    override val productParam = "productType"
    override val cursorParam = "idLessThan"
    override val openPositionsPath = "/api/v2/mix/position/all-position"

    override fun openPositionParams(product: String, settleCoin: String): Map<String, String> =
        mapOf(productParam to product, "marginCoin" to settleCoin)

    override fun fetchBalance(credentials: ExchangeCredentials): BigDecimal =
        parseBalance(getJson(credentials, PATH_ACCOUNTS, mapOf(productParam to PRODUCT)))

    /** Test seam: v2 reports only equity per margin coin, so its unrealized PnL is taken back out. */
    internal fun parseBalance(root: JsonNode): BigDecimal =
        sumStablecoins(root.path("data").takeIf { it.isArray }?.toList(), FIELD_MARGIN_COIN) { row ->
            row.dec(FIELD_EQUITY)?.subtract(row.dec(FIELD_UPNL) ?: BigDecimal.ZERO) // null uPnL: no open position
        }

    private companion object {
        const val PATH_ACCOUNTS = "/api/v2/mix/account/accounts"
        val FIELD_MARGIN_COIN = listOf("marginCoin")
        val FIELD_EQUITY = listOf("accountEquity") // in the margin coin, uPnL included (verify)
        val FIELD_UPNL = listOf("unrealizedPL") // cross + isolated (verify)
    }
}
