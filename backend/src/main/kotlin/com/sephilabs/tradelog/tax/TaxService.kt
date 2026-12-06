// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.tax

import com.sephilabs.tradelog.benchmark.BenchmarkSourceException
import com.sephilabs.tradelog.capital.CapitalHistoryService
import com.sephilabs.tradelog.capital.CapitalSnapshot
import com.sephilabs.tradelog.capital.CapitalSnapshotRepository
import com.sephilabs.tradelog.common.errors.AppException
import com.sephilabs.tradelog.position.PositionRepository
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

/** Yearly tax estimates per country from closed trades (Spain) and 1 January capital (Netherlands). */
@Service
class TaxService(
    private val positions: PositionRepository,
    private val snapshots: CapitalSnapshotRepository,
    private val history: CapitalHistoryService,
    private val rates: EurRateSource,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Transactional(readOnly = true)
    fun summary(profileId: UUID): TaxSummaryDto {
        val timeZone = history.userTimeZone(profileId)
        val zone = runCatching { ZoneId.of(timeZone) }.getOrDefault(ZoneOffset.UTC)
        val today = LocalDate.now(zone)
        val trades = positions.findAllByProfileIdAndClosedAtGreaterThanEqualAndDeletedAtIsNull(profileId, Instant.EPOCH)
        val rows = snapshots.findAllByProfileIdOrderBySnapshotDateAscExchangeAsc(profileId)

        val firstYear = listOfNotNull(
            trades.minOfOrNull { LocalDate.ofInstant(it.closedAt, zone).year },
            rows.firstOrNull()?.snapshotDate?.year,
        ).minOrNull() ?: return TaxSummaryDto(emptyList(), timeZone)

        val fx = try {
            EurConverter(rates.usdPerEur(LocalDate.of(firstYear - 1, 12, 15), today))
        } catch (ex: BenchmarkSourceException) {
            log.warn("tax_fx_unavailable reason={}", ex.message)
            throw AppException("FX_RATES_UNAVAILABLE", 502)
        }
        if (fx.isEmpty) throw AppException("FX_RATES_UNAVAILABLE", 502)

        data class YearAgg(var usd: BigDecimal = BigDecimal.ZERO, var gains: BigDecimal = BigDecimal.ZERO, var losses: BigDecimal = BigDecimal.ZERO, var count: Int = 0)
        val years = (firstYear..today.year).associateWith { YearAgg() }
        for (t in trades) {
            val day = LocalDate.ofInstant(t.closedAt, zone)
            val agg = years[day.year] ?: continue
            val eur = fx.toEur(t.netPnl, day) ?: continue
            agg.usd = agg.usd.add(t.netPnl)
            if (eur.signum() >= 0) agg.gains = agg.gains.add(eur) else agg.losses = agg.losses.add(eur.negate())
            agg.count++
        }

        val spain = TaxRules.spain(years.mapValues { (_, a) -> a.gains.subtract(a.losses) }).associateBy { it.year }

        return TaxSummaryDto(
            years = years.entries.sortedByDescending { it.key }.map { (year, agg) ->
                val es = spain.getValue(year)
                TaxYearDto(
                    year = year,
                    provisional = year > TaxRules.LAST_VERIFIED_YEAR,
                    netPnlUsd = agg.usd.money(),
                    netPnlEur = es.net.money(),
                    trades = agg.count,
                    spain = SpainTaxDto(
                        gainsEur = agg.gains.money(),
                        lossesEur = agg.losses.money(),
                        netEur = es.net.money(),
                        lossesAppliedEur = es.lossesApplied.money(),
                        taxableBaseEur = es.taxableBase.money(),
                        taxEur = es.tax,
                        carryForwardEur = es.carryForward.money(),
                    ),
                    netherlands = netherlands(year, rows, fx),
                )
            },
            timeZone = timeZone,
        )
    }

    private fun netherlands(
        year: Int,
        rows: List<CapitalSnapshot>,
        fx: EurConverter,
    ): NetherlandsTaxDto? {
        val params = TaxRules.box3(year) ?: return null
        val peildatum = LocalDate.of(year, 1, 1)
        // A row dated 1 January is the capital at the start of that day; otherwise carry each exchange's latest earlier row.
        val latest = rows.filter { !it.snapshotDate.isAfter(peildatum) }
            .groupBy { it.exchange }
            .mapValues { (_, r) -> r.maxBy { it.snapshotDate }.amount }
        val wealthUsd = if (latest.isEmpty()) null else latest.values.fold(BigDecimal.ZERO, BigDecimal::add).max(BigDecimal.ZERO)
        val wealthEur = wealthUsd?.let { fx.toEur(it, peildatum.minusDays(1)) }
        val deemed = wealthEur?.subtract(params.allowance)?.max(BigDecimal.ZERO)?.multiply(params.deemedReturn)
        return NetherlandsTaxDto(
            peildatum = peildatum,
            wealthUsd = wealthUsd?.money(),
            wealthEur = wealthEur?.money(),
            allowanceEur = params.allowance.money(),
            deemedReturnPct = params.deemedReturn.movePointRight(2).stripTrailingZeros(),
            taxRatePct = params.rate.movePointRight(2).stripTrailingZeros(),
            deemedReturnEur = deemed?.money(),
            taxEur = wealthEur?.let { TaxRules.box3Tax(it, params) },
        )
    }

    private fun BigDecimal.money(): BigDecimal = setScale(2, RoundingMode.HALF_EVEN)
}
