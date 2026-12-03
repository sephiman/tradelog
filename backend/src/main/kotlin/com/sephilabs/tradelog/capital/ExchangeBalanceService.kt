// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.capital

import com.sephilabs.tradelog.common.errors.AppException
import com.sephilabs.tradelog.connector.ConnectorRegistry
import com.sephilabs.tradelog.datasource.DataSource
import com.sephilabs.tradelog.datasource.DataSourceRepository
import com.sephilabs.tradelog.datasource.DataSourceService
import com.sephilabs.tradelog.datasource.SourceKind
import com.sephilabs.tradelog.datasource.isSyncable
import com.sephilabs.tradelog.sync.ExchangeRateLimiter
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/**
 * Reads venue balances through the connectors and stores them as EXCHANGE anchors. A venue's
 * balance is the sum over all its connected sources (sub-accounts), so a venue is only read when
 * every one of its sources can report a balance and every read succeeds — a partial sum would be
 * a wrong anchor. Network calls happen outside any transaction.
 */
@Service
class ExchangeBalanceService(
    private val dataSources: DataSourceRepository,
    private val dataSourceService: DataSourceService,
    private val registry: ConnectorRegistry,
    private val rateLimiter: ExchangeRateLimiter,
    private val history: CapitalHistoryService,
    private val settings: CapitalRiskSettingsRepository,
    private val snapshots: CapitalSnapshotRepository,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Venues of [profileId] whose live API sources can all report a balance. */
    fun balanceVenues(profileId: UUID): List<String> = sourcesByVenue(profileId).keys.sorted()

    /** "Fetch now": reads every balance venue, refreshing today's EXCHANGE values. */
    fun fetchAll(profileId: UUID): BalanceFetchResult = fetch(profileId, sourcesByVenue(profileId))

    /** After a successful sync of a [kind] source: refreshes that venue's balance, when the profile opted in. */
    fun refreshAfterSync(profileId: UUID, kind: SourceKind): BalanceFetchResult {
        val venue = kind.venueLabel ?: return BalanceFetchResult(emptyList(), emptyList())
        if (settings.findById(profileId).orElse(null)?.fetchExchangeBalances != true) {
            return BalanceFetchResult(emptyList(), emptyList())
        }
        return fetch(profileId, sourcesByVenue(profileId).filterKeys { it == venue })
    }

    /** The scheduled read: on the profile's cadence days, the venues with no anchor for today yet. */
    fun fetchDue(profileId: UUID): BalanceFetchResult {
        val setting = settings.findById(profileId).orElse(null)
        if (setting == null || !setting.fetchExchangeBalances) return BalanceFetchResult(emptyList(), emptyList())
        val today = LocalDate.now(zoneOf(profileId))
        if (!setting.snapshotFrequency.includes(today)) return BalanceFetchResult(emptyList(), emptyList())

        val anchoredToday = snapshots.findAllByProfileIdAndSnapshotDate(profileId, today)
            .filter { it.source.isAnchor }
            .map { it.exchange }
            .toSet()
        return fetch(profileId, sourcesByVenue(profileId).filterKeys { it !in anchoredToday })
    }

    private fun fetch(profileId: UUID, venues: Map<String, List<DataSource>>): BalanceFetchResult {
        val recorded = mutableListOf<String>()
        val failed = mutableListOf<String>()
        for ((venue, sources) in venues) {
            val balance = runCatching { sumBalances(sources) }
                .onFailure { log.warn("Balance read failed: profile={} venue={} detail={}", profileId, venue, it.message) }
                .getOrNull()
            if (balance == null) {
                failed += venue
                continue
            }
            if (history.recordExchangeBalance(profileId, venue, balance, Instant.now())) recorded += venue
        }
        return BalanceFetchResult(recorded.sorted(), failed.sorted())
    }

    private fun sumBalances(sources: List<DataSource>): BigDecimal =
        sources.fold(BigDecimal.ZERO) { acc, ds ->
            if (!rateLimiter.tryAcquire(ds.kind)) throw AppException.tooManyRequests("SYNC_RATE_LIMITED")
            val connector = registry.balance(ds.kind) ?: throw AppException.badRequest("BALANCE_UNAVAILABLE", ds.kind.name)
            acc.add(connector.fetchBalance(dataSourceService.credentialsOf(ds)))
        }

    private fun sourcesByVenue(profileId: UUID): Map<String, List<DataSource>> =
        dataSources.findAllByProfileIdOrderByCreatedAtAsc(profileId)
            .filter { it.isSyncable && !it.kind.isRetired() && it.kind.venueLabel != null }
            .groupBy { it.kind.venueLabel!! }
            .filterValues { sources -> sources.all { registry.balance(it.kind) != null } }

    private fun zoneOf(profileId: UUID): ZoneId =
        runCatching { ZoneId.of(history.userTimeZone(profileId)) }.getOrDefault(ZoneId.of("UTC"))
}
