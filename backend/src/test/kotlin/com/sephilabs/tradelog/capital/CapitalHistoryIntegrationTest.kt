// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.capital

import com.sephilabs.tradelog.IntegrationTestBase
import com.sephilabs.tradelog.datasource.CreateDataSourceRequest
import com.sephilabs.tradelog.datasource.DataSourceService
import com.sephilabs.tradelog.datasource.DataSourceStatus
import com.sephilabs.tradelog.datasource.SourceKind
import com.sephilabs.tradelog.datasource.UpdateDataSourceRequest
import com.sephilabs.tradelog.identity.user.User
import com.sephilabs.tradelog.identity.user.UserRepository
import com.sephilabs.tradelog.position.Position
import com.sephilabs.tradelog.position.PositionRepository
import com.sephilabs.tradelog.position.PositionSide
import com.sephilabs.tradelog.profile.Profile
import com.sephilabs.tradelog.profile.ProfileKind
import com.sephilabs.tradelog.profile.ProfileRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * Exercises the capital-history rules end to end against a real database. The user's zone is
 * Europe/Madrid (UTC+2 in summer), so day boundaries deliberately do NOT coincide with UTC.
 * Fixed dates in early July 2026 are used; assertions never depend on what "today" is beyond
 * it being at/after those dates.
 */
class CapitalHistoryIntegrationTest @Autowired constructor(
    private val history: CapitalHistoryService,
    private val capitalService: CapitalService,
    private val users: UserRepository,
    private val profiles: ProfileRepository,
    private val positions: PositionRepository,
    private val dataSourceService: DataSourceService,
    private val snapshots: CapitalSnapshotRepository,
) : IntegrationTestBase() {

    private fun newProfile(): Pair<Profile, UUID> {
        val user = users.save(
            User(email = "cap${System.nanoTime()}@example.com", passwordHash = "x", timeZone = "Europe/Madrid"),
        )
        val profile = profiles.save(Profile(userId = user.id, kind = ProfileKind.PERSONAL, name = "Main"))
        val ds = dataSourceService.create(profile.id, CreateDataSourceRequest(SourceKind.JOURNAL_CSV, "journal"))
        return profile to ds.id
    }

    private fun trade(profileId: UUID, dataSourceId: UUID, closedAt: Instant, netPnl: String, exchange: String = "Bitunix") {
        positions.save(
            Position(
                profileId = profileId, dataSourceId = dataSourceId, source = SourceKind.JOURNAL_CSV,
                externalId = "t${System.nanoTime()}", symbolBase = "BTC", symbolQuote = "USDT",
                side = PositionSide.LONG, openedAt = closedAt.minusSeconds(3600), closedAt = closedAt,
                qty = BigDecimal.ONE, entryPrice = BigDecimal("100"), exitPrice = BigDecimal("110"),
                realizedPnl = BigDecimal(netPnl), netPnl = BigDecimal(netPnl),
                fees = BigDecimal.ZERO, funding = BigDecimal.ZERO, pnlCurrency = "USDT", exchange = exchange,
            ),
        )
    }

    private fun anchor(profileId: UUID, date: LocalDate, exchange: String, amount: String) {
        history.saveAdjustments(
            profileId,
            SaveAdjustmentsRequest(date, listOf(AdjustmentEntryInput(exchange, BigDecimal(amount)))),
        )
    }

    @Test
    fun `estimate carries the latest anchor forward and applies the hard cut`() {
        val (profile, dsId) = newProfile()
        // Closed before the first anchor's day starts (Madrid): must never count.
        trade(profile.id, dsId, Instant.parse("2026-06-29T10:00:00Z"), "999")
        anchor(profile.id, LocalDate.of(2026, 7, 1), "Bitunix", "1000")
        trade(profile.id, dsId, Instant.parse("2026-07-02T10:00:00Z"), "500")
        // A later anchor settles everything before it — the +500 stops counting.
        anchor(profile.id, LocalDate.of(2026, 7, 5), "Bitunix", "2000")
        trade(profile.id, dsId, Instant.parse("2026-07-06T10:00:00Z"), "100")
        // Another exchange without any anchor: no estimate for it.
        trade(profile.id, dsId, Instant.parse("2026-07-06T11:00:00Z"), "77", exchange = "BingX")

        val estimates = history.estimateNow(profile.id)
        assertThat(estimates).hasSize(1)
        with(estimates.single()) {
            assertThat(exchange).isEqualTo("Bitunix")
            assertThat(amount).isEqualByComparingTo("2100")
            assertThat(anchorDate).isEqualTo(LocalDate.of(2026, 7, 5))
            assertThat(anchorAmount).isEqualByComparingTo("2000")
        }

        val overview = capitalService.overview(profile.id)
        assertThat(overview.hasAnchors).isTrue
        assertThat(overview.total).isEqualByComparingTo("2100")
        assertThat(overview.timeZone).isEqualTo("Europe/Madrid")
        assertThat(overview.entries.first { it.exchange == "BingX" }.amount).isNull()
    }

    @Test
    fun `daily snapshots backfill from the anchor and a manual edit re-bases the days after it`() {
        val (profile, dsId) = newProfile()
        trade(profile.id, dsId, Instant.parse("2026-07-01T10:00:00Z"), "100")
        trade(profile.id, dsId, Instant.parse("2026-07-03T10:00:00Z"), "-30")
        anchor(profile.id, LocalDate.of(2026, 7, 1), "Bitunix", "1000")

        fun valueOn(date: LocalDate): SnapshotValueDto =
            history.snapshotSeries(profile.id, date, date).days.single().values.single()

        // Start-of-day semantics: July 2 carries July 1's PnL; July 3 is unchanged; July 4 carries the loss.
        assertThat(valueOn(LocalDate.of(2026, 7, 1)).source).isEqualTo(SnapshotSource.MANUAL)
        assertThat(valueOn(LocalDate.of(2026, 7, 2)).amount).isEqualByComparingTo("1100")
        assertThat(valueOn(LocalDate.of(2026, 7, 2)).source).isEqualTo(SnapshotSource.AUTO)
        assertThat(valueOn(LocalDate.of(2026, 7, 3)).amount).isEqualByComparingTo("1100")
        assertThat(valueOn(LocalDate.of(2026, 7, 4)).amount).isEqualByComparingTo("1070")

        // Manually editing a snapshot day turns it into an anchor and re-bases what follows.
        anchor(profile.id, LocalDate.of(2026, 7, 3), "Bitunix", "5000")
        assertThat(valueOn(LocalDate.of(2026, 7, 3)).source).isEqualTo(SnapshotSource.MANUAL)
        assertThat(valueOn(LocalDate.of(2026, 7, 4)).amount).isEqualByComparingTo("4970")
        assertThat(valueOn(LocalDate.of(2026, 7, 4)).source).isEqualTo(SnapshotSource.AUTO)

        // The job's recompute never overwrites the manual value.
        history.recomputeAutoSnapshots(profile.id)
        assertThat(valueOn(LocalDate.of(2026, 7, 3)).amount).isEqualByComparingTo("5000")
        assertThat(valueOn(LocalDate.of(2026, 7, 3)).source).isEqualTo(SnapshotSource.MANUAL)

        // Removing the manual value reverts the day to auto-carried.
        history.saveAdjustments(
            profile.id,
            SaveAdjustmentsRequest(LocalDate.of(2026, 7, 3), listOf(AdjustmentEntryInput("Bitunix", null))),
        )
        assertThat(valueOn(LocalDate.of(2026, 7, 3)).amount).isEqualByComparingTo("1100")
        assertThat(valueOn(LocalDate.of(2026, 7, 3)).source).isEqualTo(SnapshotSource.AUTO)
        assertThat(valueOn(LocalDate.of(2026, 7, 4)).amount).isEqualByComparingTo("1070")
    }

    @Test
    fun `weekly cadence materializes Mondays only`() {
        val (profile, _) = newProfile()
        capitalService.updateSettings(
            profile.id,
            UpdateCapitalSettingsRequest(RiskPercentsInput(BigDecimal.ONE, BigDecimal("2")), SnapshotFrequency.WEEKLY),
        )
        anchor(profile.id, LocalDate.of(2026, 7, 1), "Bitunix", "1000") // a Wednesday

        val series = history.snapshotSeries(profile.id, null, null)
        val autoDates = series.days.filter { day -> day.values.none { it.source == SnapshotSource.MANUAL } }.map { it.date }
        assertThat(autoDates).isNotEmpty
        assertThat(autoDates).allMatch { it.dayOfWeek == DayOfWeek.MONDAY }
        assertThat(autoDates).contains(LocalDate.of(2026, 7, 6), LocalDate.of(2026, 7, 13))
        assertThat(series.days.first().date).isEqualTo(LocalDate.of(2026, 7, 1)) // the anchor itself

        // The on-demand backfill is idempotent: a second run writes, refreshes and drops nothing.
        assertThat(history.recomputeAutoSnapshots(profile.id)).isEqualTo(RecomputeResult(0, 0, 0))
    }

    @Test
    fun `roi divides period PnL after the cut by the period-start capital`() {
        val (profile, dsId) = newProfile()
        anchor(profile.id, LocalDate.of(2026, 7, 1), "Bitunix", "1000")
        trade(profile.id, dsId, Instant.parse("2026-07-02T10:00:00Z"), "100")
        anchor(profile.id, LocalDate.of(2026, 7, 5), "Bitunix", "2000")
        trade(profile.id, dsId, Instant.parse("2026-07-06T10:00:00Z"), "50")
        // A BingX trade with no BingX anchor: out of both sides of the ratio.
        trade(profile.id, dsId, Instant.parse("2026-07-06T11:00:00Z"), "9999", exchange = "BingX")

        // Period = July 4-10 in Madrid time.
        val from = Instant.parse("2026-07-03T22:00:00Z")
        val to = Instant.parse("2026-07-10T21:59:59Z")
        val roi = history.roi(profile.id, from, to, null)

        // Denominator: capital at the start of July 4 = 1000 + 100. Numerator: the July-5 anchor
        // truncates the period's trades to those closed at/after it — only the +50 counts.
        assertThat(roi.startCapital).isEqualByComparingTo("1100")
        assertThat(roi.netPnl).isEqualByComparingTo("50")
        assertThat(roi.cutDate).isEqualTo(LocalDate.of(2026, 7, 5))
        assertThat(roi.roi).isEqualByComparingTo(BigDecimal("50").divide(BigDecimal("1100"), 8, RoundingMode.HALF_EVEN))

        // Filtering to the anchored exchange gives the same figures.
        val scoped = history.roi(profile.id, from, to, "Bitunix")
        assertThat(scoped.roi).isEqualByComparingTo(roi.roi)

        // All-time: denominator is the FIRST anchor; the cut still truncates the numerator.
        val allTime = history.roi(profile.id, null, null, null)
        assertThat(allTime.startCapital).isEqualByComparingTo("1000")
        assertThat(allTime.netPnl).isEqualByComparingTo("50")

        // No snapshot or adjustment at/before the period start → unavailable.
        val early = history.roi(profile.id, Instant.parse("2026-06-01T00:00:00Z"), Instant.parse("2026-06-15T00:00:00Z"), null)
        assertThat(early.roi).isNull()
        assertThat(early.startCapital).isNull()

        // An exchange with no anchors at all → unavailable.
        assertThat(history.roi(profile.id, from, to, "BingX").roi).isNull()
    }

    @Test
    fun `deleting a snapshot day prunes off-cadence rows but cadence days re-materialize`() {
        val (profile, dsId) = newProfile()
        trade(profile.id, dsId, Instant.parse("2026-07-02T10:00:00Z"), "100")
        // DAILY first, so every day gets a row; then WEEKLY, which keeps the daily rows around.
        anchor(profile.id, LocalDate.of(2026, 7, 1), "Bitunix", "1000")
        capitalService.updateSettings(
            profile.id,
            UpdateCapitalSettingsRequest(RiskPercentsInput(BigDecimal.ONE, BigDecimal("2")), SnapshotFrequency.WEEKLY),
        )
        fun dayRows(date: LocalDate) = history.snapshotSeries(profile.id, date, date).days

        // Off-cadence day (Thursday July 2): the leftover daily row is pruned for good.
        assertThat(dayRows(LocalDate.of(2026, 7, 2))).hasSize(1)
        history.deleteSnapshotDay(profile.id, LocalDate.of(2026, 7, 2))
        assertThat(dayRows(LocalDate.of(2026, 7, 2))).isEmpty()
        history.recomputeAutoSnapshots(profile.id) // what the job does — must not resurrect it
        assertThat(dayRows(LocalDate.of(2026, 7, 2))).isEmpty()

        // Cadence day (Monday July 6): deletion re-materializes immediately with the same value.
        history.deleteSnapshotDay(profile.id, LocalDate.of(2026, 7, 6))
        val monday = dayRows(LocalDate.of(2026, 7, 6)).single().values.single()
        assertThat(monday.amount).isEqualByComparingTo("1100")
        assertThat(monday.source).isEqualTo(SnapshotSource.AUTO)

        // Deleting a day with a MANUAL value removes the anchor and re-bases what follows.
        anchor(profile.id, LocalDate.of(2026, 7, 6), "Bitunix", "5000")
        history.deleteSnapshotDay(profile.id, LocalDate.of(2026, 7, 6))
        assertThat(history.listAdjustments(profile.id)).hasSize(1) // only the July-1 anchor remains
        assertThat(dayRows(LocalDate.of(2026, 7, 6)).single().values.single().amount).isEqualByComparingTo("1100")
    }

    @Test
    fun `adjustment lifecycle - patch moves the anchor and delete drops orphaned autos`() {
        val (profile, dsId) = newProfile()
        trade(profile.id, dsId, Instant.parse("2026-07-02T10:00:00Z"), "100")
        anchor(profile.id, LocalDate.of(2026, 7, 1), "Bitunix", "1000")
        val adjustment = history.listAdjustments(profile.id).single()

        // Moving the anchor to a later date re-bases the series there.
        history.patchAdjustment(
            profile.id, adjustment.id,
            PatchAdjustmentRequest(date = LocalDate.of(2026, 7, 3), amount = BigDecimal("1500")),
        )
        val series = history.snapshotSeries(profile.id, null, null)
        assertThat(series.days.first().date).isEqualTo(LocalDate.of(2026, 7, 3))
        assertThat(series.days.first().values.single().amount).isEqualByComparingTo("1500")
        // The +100 of July 2 was settled into the moved anchor — days after it carry 1500 flat.
        assertThat(
            history.snapshotSeries(profile.id, LocalDate.of(2026, 7, 4), LocalDate.of(2026, 7, 4))
                .days.single().values.single().amount,
        ).isEqualByComparingTo("1500")

        // Future dates are rejected.
        assertThatThrownBy {
            history.patchAdjustment(profile.id, adjustment.id, PatchAdjustmentRequest(date = LocalDate.now().plusDays(3)))
        }.hasMessageContaining("INVALID_PARAMETER")

        // Deleting the only anchor removes the whole derived series.
        history.deleteAdjustment(profile.id, adjustment.id)
        assertThat(history.listAdjustments(profile.id)).isEmpty()
        assertThat(snapshots.findAllByProfileIdOrderBySnapshotDateAscExchangeAsc(profile.id)).isEmpty()
        assertThat(history.estimateNow(profile.id)).isEmpty()
        assertThat(history.roi(profile.id, null, null, null).roi).isNull()
    }

    @Test
    fun `monthlyRoi computes monthly ROI series with gaps before the first anchor`() {
        val (profile, dsId) = newProfile()
        anchor(profile.id, LocalDate.of(2026, 7, 1), "Bitunix", "1000")
        trade(profile.id, dsId, Instant.parse("2026-07-10T10:00:00Z"), "100")
        trade(profile.id, dsId, Instant.parse("2026-08-05T10:00:00Z"), "-50")
        // Saving the anchor already materialized the AUTO series up to today, valuing every day at
        // 1000 because no trade existed yet. Trades inserted straight through the repository skip
        // the refresh a real sync or import performs (SyncService does exactly this call), so
        // without it the stored 1 Aug value stays stale and August reads its capital as 1000.
        // Whether "today" is before or after these dates then changes the result — which is how
        // this test silently started failing once the calendar rolled into August 2026.
        history.recomputeAutoSnapshots(profile.id)

        val monthly = history.monthlyRoi(profile.id, 2026, null)
        assertThat(monthly).hasSize(12)

        // Months 1 to 6 (Jan-Jun) have no anchor at or before their start -> null (gap)
        for (m in 1..6) {
            val item = monthly.first { it.month == m }
            assertThat(item.roi).isNull()
            assertThat(item.startCapital).isNull()
            assertThat(item.netPnl).isNull()
        }

        // July (month 7): startCapital = 1000, netPnl = 100 -> ROI = 100 / 1000 = 0.1
        val july = monthly.first { it.month == 7 }
        assertThat(july.startCapital).isEqualByComparingTo("1000")
        assertThat(july.netPnl).isEqualByComparingTo("100")
        assertThat(july.roi).isEqualByComparingTo(BigDecimal("100").divide(BigDecimal("1000"), 8, RoundingMode.HALF_EVEN))

        // August (month 8): startCapital at Aug 1 = 1000 + 100 = 1100, netPnl = -50 -> ROI = -50 / 1100
        val aug = monthly.first { it.month == 8 }
        assertThat(aug.startCapital).isEqualByComparingTo("1100")
        assertThat(aug.netPnl).isEqualByComparingTo("-50")
        assertThat(aug.roi).isEqualByComparingTo(BigDecimal("-50").divide(BigDecimal("1100"), 8, RoundingMode.HALF_EVEN))

        // Unanchored exchange filtering -> all gaps
        val bingx = history.monthlyRoi(profile.id, 2026, "BingX")
        assertThat(bingx).hasSize(12)
        assertThat(bingx).allMatch { it.roi == null && it.startCapital == null }
    }

    /**
     * A wound-down venue: the exchange closed, the funds were withdrawn to 0 and the source was
     * frozen. It must go quiet in the forward-looking capital & risk block without disappearing —
     * the entry, its history and its PnL all stay, because they are real trades from a real period.
     */
    @Test
    fun `a venue at zero with nothing left feeding it is dormant, but its history still counts`() {
        val (profile, dsId) = newProfile()
        val bitmart = dataSourceService.create(
            profile.id,
            CreateDataSourceRequest(SourceKind.BITMART, "bitmart", "k", "s"),
        )
        trade(profile.id, dsId, Instant.parse("2026-07-02T10:00:00Z"), "250", exchange = "BitMart")
        anchor(profile.id, LocalDate.of(2026, 7, 1), "BitMart", "1000")
        // The withdrawal: an ordinary anchor to 0, not a PnL loss. Nothing trades there afterwards.
        anchor(profile.id, LocalDate.of(2026, 7, 20), "BitMart", "0")
        // A live venue also sitting at 0 — it must NOT be dormant; capital can still arrive there.
        dataSourceService.create(profile.id, CreateDataSourceRequest(SourceKind.BITUNIX, "bitunix", "k", "s"))
        anchor(profile.id, LocalDate.of(2026, 7, 20), "Bitunix", "0")
        trade(profile.id, dsId, Instant.parse("2026-07-03T10:00:00Z"), "60", exchange = "Bitunix")

        // While the source is still live, a zero balance alone is not enough to go dormant.
        assertThat(capitalService.overview(profile.id).entries.single { it.exchange == "BitMart" }.dormant).isFalse

        dataSourceService.update(
            profile.id,
            bitmart.id,
            UpdateDataSourceRequest(status = DataSourceStatus.DISABLED),
        )

        val overview = capitalService.overview(profile.id)
        with(overview.entries.single { it.exchange == "BitMart" }) {
            assertThat(dormant).isTrue
            assertThat(amount).isEqualByComparingTo("0")
            // Still anchored and still listed — the Capital page and the Exchange filter keep it.
            assertThat(anchorDate).isEqualTo(LocalDate.of(2026, 7, 20))
        }
        assertThat(overview.knownExchanges).contains("BitMart")
        // A live venue at 0 stays in the risk block: it is flat, not finished.
        assertThat(overview.entries.single { it.exchange == "Bitunix" }.dormant).isFalse

        // The hard cut still applies to the closed venue's own history: the +250 closed before the
        // 2026-07-20 anchor is settled into it, so the balance is 0 rather than 250.
        assertThat(history.estimateNow(profile.id).single { it.exchange == "BitMart" }.amount)
            .isEqualByComparingTo("0")
        // And its trades are untouched, so ROI for the period it was alive is unchanged: July 1-15
        // in Madrid time, denominated by the 1000 anchor that opened the period.
        val july = history.roi(
            profile.id,
            Instant.parse("2026-06-30T22:00:00Z"),
            Instant.parse("2026-07-15T21:59:59Z"),
            "BitMart",
        )
        assertThat(july.startCapital).isEqualByComparingTo("1000")
        assertThat(july.netPnl).isEqualByComparingTo("250")
    }

    @Test
    fun `an exchange balance backs out pnl closed earlier today and re-bases the carried estimate`() {
        val (profile, dsId) = newProfile()
        anchor(profile.id, LocalDate.of(2026, 7, 1), "Bitunix", "1000")
        // July 3 in Madrid starts at 2026-07-02T22:00Z; this trade closed that morning, before the read.
        trade(profile.id, dsId, Instant.parse("2026-07-03T08:00:00Z"), "50")

        val written = history.recordExchangeBalance(
            profile.id, "Bitunix", BigDecimal("1250"), Instant.parse("2026-07-03T12:00:00Z"),
        )

        assertThat(written).isTrue
        val july3 = storedOn(profile.id, LocalDate.of(2026, 7, 3))
        assertThat(july3.source).isEqualTo(SnapshotSource.EXCHANGE)
        assertThat(july3.amount).isEqualByComparingTo("1200")
        assertThat(storedOn(profile.id, LocalDate.of(2026, 7, 4)).amount).isEqualByComparingTo("1250")
        assertThat(history.estimateNow(profile.id).single().amount).isEqualByComparingTo("1250")
        // An exchange reading is not an adjustment the user made.
        assertThat(history.listAdjustments(profile.id)).hasSize(1)
    }

    @Test
    fun `a manual value on the same day wins over an exchange balance`() {
        val (profile, _) = newProfile()
        anchor(profile.id, LocalDate.of(2026, 7, 3), "Bitunix", "1000")

        val written = history.recordExchangeBalance(
            profile.id, "Bitunix", BigDecimal("4321"), Instant.parse("2026-07-03T12:00:00Z"),
        )

        assertThat(written).isFalse
        val july3 = storedOn(profile.id, LocalDate.of(2026, 7, 3))
        assertThat(july3.source).isEqualTo(SnapshotSource.MANUAL)
        assertThat(july3.amount).isEqualByComparingTo("1000")
    }

    @Test
    fun `an exchange balance inside the period does not cut roi`() {
        val (profile, dsId) = newProfile()
        anchor(profile.id, LocalDate.of(2026, 7, 1), "Bitunix", "1000")
        trade(profile.id, dsId, Instant.parse("2026-07-02T10:00:00Z"), "100")
        history.recordExchangeBalance(profile.id, "Bitunix", BigDecimal("1100"), Instant.parse("2026-07-03T06:00:00Z"))
        trade(profile.id, dsId, Instant.parse("2026-07-04T10:00:00Z"), "50")

        val roi = history.roi(
            profile.id, Instant.parse("2026-06-30T22:00:00Z"), Instant.parse("2026-07-10T21:59:59Z"), null,
        )

        assertThat(roi.startCapital).isEqualByComparingTo("1000")
        assertThat(roi.netPnl).isEqualByComparingTo("150")
        assertThat(roi.cutDate).isNull()
    }

    private fun storedOn(profileId: UUID, date: LocalDate): SnapshotValueDto =
        history.snapshotSeries(profileId, date, date).days.single().values.single()
}
