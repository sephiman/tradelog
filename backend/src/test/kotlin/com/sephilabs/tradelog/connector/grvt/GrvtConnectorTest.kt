// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector.grvt

import com.fasterxml.jackson.databind.ObjectMapper
import com.sephilabs.tradelog.common.errors.AppException
import com.sephilabs.tradelog.config.AppProperties
import com.sephilabs.tradelog.connector.Symbol
import com.sephilabs.tradelog.position.PositionSide
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

// The login host is fixed to edge.grvt.io, so account_summary and positions bodies are fed to the parsing seams directly.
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

    @Test
    fun `maps open long and short positions from the signed base size`() {
        val body = mapper.readTree(
            """{"result":[
                {"event_time":"1697788800000000000","sub_account_id":"2147483647","instrument":"BTC_USDT_Perp",
                 "size":"0.5","notional":"32500","entry_price":"64000","exit_price":"0","mark_price":"65000",
                 "unrealized_pnl":"500","realized_pnl":"0","total_pnl":"500","roi":"0.1","quote_index_price":"1",
                 "est_liquidation_price":"52000","leverage":"10","cumulative_fee":"-3.2",
                 "cumulative_realized_funding_payment":"0.4","margin_type":"ISOLATED","isolated_balance":"3250"},
                {"event_time":"1697788800000000000","sub_account_id":"2147483647","instrument":"ETH_USDT_Perp",
                 "size":"-2","entry_price":"3000","mark_price":"3100","unrealized_pnl":"-200",
                 "est_liquidation_price":"3600","leverage":"5","margin_type":"CROSS"}]}""",
        )

        val positions = connector.mapOpenPositions(body)

        assertThat(positions).hasSize(2)
        val long = positions[0]
        assertThat(long.symbol).isEqualTo(Symbol("BTC", "USDT"))
        assertThat(long.side).isEqualTo(PositionSide.LONG)
        assertThat(long.qty).isEqualByComparingTo("0.5")
        assertThat(long.entryPrice).isEqualByComparingTo("64000")
        assertThat(long.markPrice).isEqualByComparingTo("65000")
        assertThat(long.unrealizedPnl).isEqualByComparingTo("500")
        assertThat(long.leverage).isEqualByComparingTo("10")
        assertThat(long.margin).isEqualByComparingTo("3250")
        assertThat(long.liquidationPrice).isEqualByComparingTo("52000")
        assertThat(long.currency).isEqualTo("USDT")
        val short = positions[1]
        assertThat(short.side).isEqualTo(PositionSide.SHORT)
        assertThat(short.qty).isEqualByComparingTo("2")
        assertThat(short.unrealizedPnl).isEqualByComparingTo("-200")
        assertThat(short.margin).isNull()
    }

    @Test
    fun `skips zero-size open positions`() {
        val body = mapper.readTree("""{"result":[{"instrument":"BTC_USDT_Perp","size":"0","entry_price":"64000"}]}""")

        assertThat(connector.mapOpenPositions(body)).isEmpty()
    }

    @Test
    fun `leaves fields the venue omits null rather than zero`() {
        val body = mapper.readTree("""{"result":[{"instrument":"SOL_USDT_Perp","size":"-10","est_liquidation_price":"0"}]}""")

        val position = connector.mapOpenPositions(body).single()

        assertThat(position.qty).isEqualByComparingTo("10")
        assertThat(position.entryPrice).isNull()
        assertThat(position.markPrice).isNull()
        assertThat(position.unrealizedPnl).isNull()
        assertThat(position.leverage).isNull()
        assertThat(position.margin).isNull()
        assertThat(position.liquidationPrice).isNull()
        assertThat(position.openedAt).isNull()
    }
}
