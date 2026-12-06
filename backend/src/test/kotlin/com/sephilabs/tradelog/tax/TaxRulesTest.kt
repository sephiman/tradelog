// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.tax

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class TaxRulesTest {
    private fun bd(s: String) = BigDecimal(s)

    @Test
    fun `spanish savings scale is progressive`() {
        val scale = TaxRules.spainScale(2025)!!
        assertThat(TaxRules.progressive(bd("6000"), scale)).isEqualByComparingTo("1140")
        // 6000×19% + 44000×21% + 10000×23%
        assertThat(TaxRules.progressive(bd("60000"), scale)).isEqualByComparingTo("12680")
        // top bracket moved from 28% to 30% in 2025
        val over = bd("310000")
        assertThat(TaxRules.progressive(over, scale).subtract(TaxRules.progressive(over, TaxRules.spainScale(2024)!!)))
            .isEqualByComparingTo("200")
        assertThat(TaxRules.progressive(bd("-5"), scale)).isEqualByComparingTo("0")
    }

    @Test
    fun `losses carry forward four years oldest first`() {
        val result = TaxRules.spain(
            mapOf(2020 to bd("-1000"), 2021 to bd("-500"), 2022 to bd("600"), 2025 to bd("2000")),
        ).associateBy { it.year }

        assertThat(result.getValue(2021).carryForward).isEqualByComparingTo("1500")
        assertThat(result.getValue(2022).lossesApplied).isEqualByComparingTo("600")
        assertThat(result.getValue(2022).taxableBase).isEqualByComparingTo("0")
        assertThat(result.getValue(2022).tax).isEqualByComparingTo("0")
        // The 2020 remainder (400) expired after 2024; only 2021's 500 is left in 2025.
        assertThat(result.getValue(2025).lossesApplied).isEqualByComparingTo("500")
        assertThat(result.getValue(2025).taxableBase).isEqualByComparingTo("1500")
        assertThat(result.getValue(2025).carryForward).isEqualByComparingTo("0")
        assertThat(result.keys).containsExactlyInAnyOrder(2020, 2021, 2022, 2023, 2024, 2025)
    }

    @Test
    fun `box 3 taxes only the deemed return above the allowance`() {
        val p2025 = TaxRules.box3(2025)!!
        assertThat(TaxRules.box3Tax(bd("50000"), p2025)).isEqualByComparingTo("0")
        // (100000 − 57684) × 5.88% × 36%
        assertThat(TaxRules.box3Tax(bd("100000"), p2025)).isEqualByComparingTo("895.75")
        assertThat(TaxRules.box3(2021)).isNull()
        assertThat(TaxRules.box3(2030)).isEqualTo(TaxRules.box3(2026))
    }
}
