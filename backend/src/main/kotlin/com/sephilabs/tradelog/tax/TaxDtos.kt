// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.tax

import com.fasterxml.jackson.annotation.JsonFormat
import java.math.BigDecimal
import java.time.LocalDate

/** Spain: realized net results are capital gains taxed in the savings base, after the 4-year loss carry-forward. */
data class SpainTaxDto(
    @JsonFormat(shape = JsonFormat.Shape.STRING) val gainsEur: BigDecimal,
    @JsonFormat(shape = JsonFormat.Shape.STRING) val lossesEur: BigDecimal,
    @JsonFormat(shape = JsonFormat.Shape.STRING) val netEur: BigDecimal,
    @JsonFormat(shape = JsonFormat.Shape.STRING) val lossesAppliedEur: BigDecimal,
    @JsonFormat(shape = JsonFormat.Shape.STRING) val taxableBaseEur: BigDecimal,
    @JsonFormat(shape = JsonFormat.Shape.STRING) val taxEur: BigDecimal?,
    @JsonFormat(shape = JsonFormat.Shape.STRING) val carryForwardEur: BigDecimal,
)

/** Netherlands Box 3: only the wealth on 1 January counts, through a deemed return; realized gains are not taxed. */
data class NetherlandsTaxDto(
    val peildatum: LocalDate,
    @JsonFormat(shape = JsonFormat.Shape.STRING) val wealthUsd: BigDecimal?,
    @JsonFormat(shape = JsonFormat.Shape.STRING) val wealthEur: BigDecimal?,
    @JsonFormat(shape = JsonFormat.Shape.STRING) val allowanceEur: BigDecimal,
    @JsonFormat(shape = JsonFormat.Shape.STRING) val deemedReturnPct: BigDecimal,
    @JsonFormat(shape = JsonFormat.Shape.STRING) val taxRatePct: BigDecimal,
    @JsonFormat(shape = JsonFormat.Shape.STRING) val deemedReturnEur: BigDecimal?,
    @JsonFormat(shape = JsonFormat.Shape.STRING) val taxEur: BigDecimal?,
)

data class TaxYearDto(
    val year: Int,
    /** True when the year's rates are carried over from the last verified year. */
    val provisional: Boolean,
    @JsonFormat(shape = JsonFormat.Shape.STRING) val netPnlUsd: BigDecimal,
    @JsonFormat(shape = JsonFormat.Shape.STRING) val netPnlEur: BigDecimal,
    val trades: Int,
    val spain: SpainTaxDto,
    /** Null before 2022, when Box 3 used a different (bracketed) regime. */
    val netherlands: NetherlandsTaxDto?,
)

data class TaxSummaryDto(val years: List<TaxYearDto>, val timeZone: String)
