// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.tax

import java.math.BigDecimal
import java.math.RoundingMode

/** One progressive bracket: [rate] applies to the part of the base above [from]. */
data class Bracket(val from: BigDecimal, val rate: BigDecimal)

/** Box 3 parameters of one year: deemed return on "overige bezittingen", tax rate and tax-free allowance. */
data class Box3Params(val deemedReturn: BigDecimal, val rate: BigDecimal, val allowance: BigDecimal)

/** Result of one Spanish year after offsetting earlier losses. */
data class SpainYear(
    val year: Int,
    val net: BigDecimal,
    val lossesApplied: BigDecimal,
    val taxableBase: BigDecimal,
    val tax: BigDecimal?,
    val carryForward: BigDecimal,
)

/** Estimate-only tax rules; state scale of territorio común and the forfaitair Box 3 regime. */
object TaxRules {
    private fun bd(s: String) = BigDecimal(s)
    private fun pct(s: String) = BigDecimal(s).movePointLeft(2)

    /** Spanish savings-base scale (state + regional general rates combined), by first year in force. */
    private val SPAIN_SCALES: List<Pair<Int, List<Bracket>>> = listOf(
        2016 to listOf(Bracket(bd("0"), pct("19")), Bracket(bd("6000"), pct("21")), Bracket(bd("50000"), pct("23"))),
        2021 to listOf(
            Bracket(bd("0"), pct("19")), Bracket(bd("6000"), pct("21")), Bracket(bd("50000"), pct("23")),
            Bracket(bd("200000"), pct("26")),
        ),
        2023 to listOf(
            Bracket(bd("0"), pct("19")), Bracket(bd("6000"), pct("21")), Bracket(bd("50000"), pct("23")),
            Bracket(bd("200000"), pct("27")), Bracket(bd("300000"), pct("28")),
        ),
        2025 to listOf(
            Bracket(bd("0"), pct("19")), Bracket(bd("6000"), pct("21")), Bracket(bd("50000"), pct("23")),
            Bracket(bd("200000"), pct("27")), Bracket(bd("300000"), pct("30")),
        ),
    )

    /** Net capital losses may offset gains of the following four years. */
    const val SPAIN_LOSS_CARRY_YEARS = 4

    private val BOX3: Map<Int, Box3Params> = mapOf(
        2022 to Box3Params(pct("5.53"), pct("31"), bd("50650")),
        2023 to Box3Params(pct("6.17"), pct("32"), bd("57000")),
        2024 to Box3Params(pct("6.04"), pct("36"), bd("57000")),
        2025 to Box3Params(pct("5.88"), pct("36"), bd("57684")),
        2026 to Box3Params(pct("6.00"), pct("36"), bd("59357")),
    )

    fun spainScale(year: Int): List<Bracket>? = SPAIN_SCALES.lastOrNull { it.first <= year }?.second

    // Years past the last known one reuse its parameters; the UI flags them as provisional.
    fun box3(year: Int): Box3Params? =
        if (year < BOX3.keys.min()) null else BOX3[year] ?: BOX3.getValue(BOX3.keys.max())

    /** Last year whose parameters were checked against published rates; later years reuse the latest. */
    const val LAST_VERIFIED_YEAR = 2026

    fun progressive(base: BigDecimal, scale: List<Bracket>): BigDecimal {
        if (base.signum() <= 0) return BigDecimal.ZERO
        var tax = BigDecimal.ZERO
        scale.forEachIndexed { i, b ->
            val upper = scale.getOrNull(i + 1)?.from
            if (base <= b.from) return@forEachIndexed
            val slice = (if (upper != null && base > upper) upper else base).subtract(b.from)
            tax = tax.add(slice.multiply(b.rate))
        }
        return tax.setScale(2, RoundingMode.HALF_EVEN)
    }

    /** Applies the Spanish 4-year loss carry-forward across consecutive years of net results. */
    fun spain(netByYear: Map<Int, BigDecimal>): List<SpainYear> {
        val pending = ArrayDeque<Pair<Int, BigDecimal>>() // (origin year, remaining loss), oldest first
        return netByYear.keys.sorted().let { years -> (years.first()..years.last()) }.map { year ->
            val net = netByYear[year] ?: BigDecimal.ZERO
            pending.removeAll { year - it.first > SPAIN_LOSS_CARRY_YEARS }
            var applied = BigDecimal.ZERO
            var base = BigDecimal.ZERO
            if (net.signum() > 0) {
                var left = net
                while (left.signum() > 0 && pending.isNotEmpty()) {
                    val (origin, loss) = pending.removeFirst()
                    val use = loss.min(left)
                    left = left.subtract(use)
                    applied = applied.add(use)
                    if (loss > use) pending.addFirst(origin to loss.subtract(use))
                }
                base = left
            } else if (net.signum() < 0) {
                pending.addLast(year to net.negate())
            }
            SpainYear(
                year = year,
                net = net,
                lossesApplied = applied,
                taxableBase = base,
                tax = spainScale(year)?.let { progressive(base, it) },
                carryForward = pending.fold(BigDecimal.ZERO) { acc, p -> acc.add(p.second) },
            )
        }
    }

    /** Forfaitair Box 3 tax when the whole base is "overige bezittingen": rate × deemed% × (wealth − allowance). */
    fun box3Tax(wealth: BigDecimal, params: Box3Params, allowance: BigDecimal = params.allowance): BigDecimal {
        val above = wealth.subtract(allowance)
        if (above.signum() <= 0) return BigDecimal.ZERO
        return above.multiply(params.deemedReturn).multiply(params.rate).setScale(2, RoundingMode.HALF_EVEN)
    }
}
