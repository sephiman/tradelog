// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.grvt

import com.fasterxml.jackson.databind.ObjectMapper
import com.sephilabs.tradelog.common.errors.AppException
import com.sephilabs.tradelog.config.AppProperties
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

// The login host is fixed to edge.grvt.io, so the account_summary body is fed to the parsing seam directly.
class GrvtConnectorTest {

    private val mapper = ObjectMapper()
    private val connector = GrvtConnector(AppProperties(), mapper)

    private fun summary(spotBalances: String) = mapper.readTree(
        """{"result":{"event_time":"1697788800000000000","sub_account_id":"2147483647","margin_type":"SIMPLE_CROSS_MARGIN",
            "settle_currency":"USDT","unrealized_pnl":"-42.5","total_equity":"2057.5","initial_margin":"300",
            "maintenance_margin":"150","available_balance":"1757.5","spot_balances":[$spotBalances],"positions":[],
            "settle_index_price":"1.0","derisk_margin":"0","derisk_to_maintenance_margin_ratio":"0"}}""",
    )

    @Test
    fun `returns the USDT and USDC spot balance excluding unrealized pnl`() {
        val body = summary(
            """{"currency":"USDT","balance":"2000","index_price":"1.0"},
               {"currency":"USDC","balance":"100","index_price":"0.9999"},
               {"currency":"ETH","balance":"1","index_price":"3000"}""",
        )

        assertThat(connector.parseBalance(body)).isEqualByComparingTo("2100")
    }

    @Test
    fun `fails as unavailable when the summary carries no spot balances`() {
        val body = mapper.readTree("""{"result":{"sub_account_id":"2147483647","total_equity":"2057.5"}}""")

        assertThatThrownBy { connector.parseBalance(body) }
            .isInstanceOf(AppException::class.java)
            .hasFieldOrPropertyWithValue("code", "BALANCE_UNAVAILABLE")
    }
}
