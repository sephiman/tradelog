// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.sync

import com.sephilabs.tradelog.capital.CapitalHistoryService
import com.sephilabs.tradelog.capital.ExchangeBalanceService
import com.sephilabs.tradelog.common.errors.AppException
import com.sephilabs.tradelog.config.AppProperties
import com.sephilabs.tradelog.connector.ConnectorRegistry
import com.sephilabs.tradelog.connector.PositionRecord
import com.sephilabs.tradelog.connector.VenueUnreachableException
import com.sephilabs.tradelog.datasource.DataSource
import com.sephilabs.tradelog.datasource.DataSourceRepository
import com.sephilabs.tradelog.datasource.DataSourceService
import com.sephilabs.tradelog.observability.AppMetrics
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Orchestrates one synchronisation of a data source (template method): rate-limit → start run →
 * fetch from the connector (network, no DB transaction) → idempotent upsert + cursor advance + run
 * finalisation (transactional, in [SyncStore]). Credential/permission failures move the source to
 * ERROR with an actionable i18n code rather than throwing; an unreachable venue leaves it alone.
 */
@Service
class SyncService(
    private val registry: ConnectorRegistry,
    private val dataSources: DataSourceRepository,
    private val dataSourceService: DataSourceService,
    private val store: SyncStore,
    private val rateLimiter: ExchangeRateLimiter,
    private val props: AppProperties,
    private val metrics: AppMetrics,
    private val capitalHistory: CapitalHistoryService,
    private val balances: ExchangeBalanceService,
) {
    private val log = LoggerFactory.getLogger(SyncService::class.java)

    /** Manual sync of one owned data source. API sources only; Quantfury is synced via PDF upload. */
    fun syncDataSource(profileId: UUID, dataSourceId: UUID, trigger: SyncTrigger): SyncRunDto {
        val ds = dataSources.findByIdAndProfileId(dataSourceId, profileId)
            ?: throw AppException.notFound("DATA_SOURCE_NOT_FOUND")
        if (!ds.kind.isApi) throw AppException.badRequest("DATA_SOURCE_NOT_SYNCABLE")
        return syncApiSource(ds, trigger)
    }

    /**
     * Source ids with a run currently in flight. The login sweep, the nightly sweep, a manual sync
     * and a file upload can all fire for the same source at once; two concurrent upserts of the same
     * source race on the (data source, external id) unique index and spuriously mark a legitimate
     * run as ERROR. In-process is sufficient — the app runs as a single instance.
     */
    private val inFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<UUID>()

    private fun <T> withSourceLock(dataSourceId: UUID, block: () -> T): T {
        if (!inFlight.add(dataSourceId)) throw AppException.tooManyRequests("SYNC_ALREADY_RUNNING")
        try {
            return block()
        } finally {
            inFlight.remove(dataSourceId)
        }
    }

    /** Core API sync used by both manual and on-login triggers. Throws only on rate limiting (429). */
    fun syncApiSource(ds: DataSource, trigger: SyncTrigger): SyncRunDto = withSourceLock(ds.id) {
        // Past its closing date the venue has no API left: freeze the source once, and no later
        // sweep picks it up. Its history is kept.
        if (ds.kind.isRetired()) {
            log.info("Sync skipped: source={} kind={} venue closed at {}", ds.id, ds.kind, ds.kind.retiredAt)
            store.freezeRetired(ds.id)
            throw AppException.badRequest("DATA_SOURCE_EXCHANGE_CLOSED", detail = ds.kind.venueLabel)
        }
        if (!rateLimiter.tryAcquire(ds.kind)) throw AppException.tooManyRequests("SYNC_RATE_LIMITED")
        val connector = registry.api(ds.kind)
        val run = store.startRun(ds.id, trigger)
        log.info("Sync starting: profile={} source={} kind={} trigger={} run={}", ds.profileId, ds.id, ds.kind, trigger, run.id)
        try {
            val creds = dataSourceService.credentialsOf(ds)
            val cursor = dataSourceService.cursorOf(ds)
            val batch = connector.fetchClosedPositions(creds, cursor, ds.syncFrom ?: backfillFloor())
            val finished = store.completeApiSuccess(ds.id, run.id, batch.records, batch.nextCursor)
            metrics.syncRun(ds.kind.name, trigger.name, "success")
            metrics.positionsUpserted(ds.kind.name, finished.inserted + finished.updated)
            log.info("Sync success: source={} kind={} inserted={} updated={}", ds.id, ds.kind, finished.inserted, finished.updated)
            refreshCapitalSnapshots(ds.profileId, finished)
            refreshBalance(ds)
            SyncRunDto.of(finished)
        } catch (e: VenueUnreachableException) {
            // An outage, not a broken source: it keeps its status, so the next sweep retries it.
            log.warn("Sync unreachable: source={} kind={} detail={}", ds.id, ds.kind, e.message)
            val finished = store.completeUnreachable(run.id)
            metrics.syncRun(ds.kind.name, trigger.name, "unreachable")
            SyncRunDto.of(finished)
        } catch (e: Exception) {
            val code = (e as? AppException)?.code ?: "SYNC_FAILED"
            val detail = e.message?.takeIf { it.isNotBlank() && it != code } ?: code
            log.warn("Sync failed: source={} kind={} code={} detail={}", ds.id, ds.kind, code, detail, e)
            val finished = store.completeError(ds.id, run.id, code, detail)
            metrics.syncRun(ds.kind.name, trigger.name, "error")
            SyncRunDto.of(finished)
        }
    }

    /**
     * Syncs a batch of API sources in sequence, isolating failures so one bad source (or a
     * rate-limit) never stops the rest. [spacingMs] paces successive sources to keep the sweep
     * well under the per-exchange quota — used by the daily sweep; on-login passes 0 (the user is
     * waiting). Returns when all sources are processed or the thread is interrupted.
     */
    fun syncEach(sources: List<DataSource>, trigger: SyncTrigger, spacingMs: Long = 0) {
        sources.forEachIndexed { index, ds ->
            if (index > 0 && spacingMs > 0) {
                try {
                    Thread.sleep(spacingMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
            try {
                syncApiSource(ds, trigger)
            } catch (e: AppException) {
                // Rate-limited or transient — skip; the next sweep (or a login/manual sync) retries it.
                log.info("Sweep skipped source {} ({}): {}", ds.id, ds.kind, e.code)
            } catch (e: Exception) {
                log.warn("Sweep error for source {} ({})", ds.id, ds.kind, e)
            }
        }
    }

    /** Persist a batch parsed from a file source (Quantfury PDF, Journal CSV). */
    fun importFile(ds: DataSource, records: List<PositionRecord>, trigger: SyncTrigger): SyncRunDto = withSourceLock(ds.id) {
        val run = store.startRun(ds.id, trigger)
        try {
            val finished = store.completeFileSuccess(ds.id, run.id, records)
            metrics.syncRun(ds.kind.name, trigger.name, "success")
            metrics.positionsUpserted(ds.kind.name, finished.inserted + finished.updated)
            log.info(
                "Import success: profile={} source={} kind={} trigger={} inserted={} updated={}",
                ds.profileId, ds.id, ds.kind, trigger, finished.inserted, finished.updated,
            )
            refreshCapitalSnapshots(ds.profileId, finished)
            SyncRunDto.of(finished)
        } catch (e: Exception) {
            val code = (e as? AppException)?.code ?: "IMPORT_FAILED"
            val detail = e.message?.takeIf { it.isNotBlank() && it != code } ?: code
            log.warn("Import failed: source={} kind={} code={} detail={}", ds.id, ds.kind, code, detail, e)
            val finished = store.completeError(ds.id, run.id, code, detail)
            metrics.syncRun(ds.kind.name, trigger.name, "error")
            SyncRunDto.of(finished)
        }
    }

    /**
     * Re-derives the profile's AUTO capital snapshots right after a run lands new or changed trades,
     * so the capital chart and ROI base reflect them immediately instead of waiting for the hourly
     * job. Skipped when nothing changed. MANUAL anchors are never touched (the recompute preserves
     * them by design). Runs in its own transaction after the upsert has committed and is guarded:
     * the run has already succeeded, so a recompute failure only logs — it never fails the sync.
     */
    private fun refreshCapitalSnapshots(profileId: UUID, run: SyncRun) {
        if (run.inserted + run.updated == 0) return
        runCatching { capitalHistory.recomputeAutoSnapshots(profileId) }
            .onFailure { log.warn("Capital snapshot refresh after sync failed for profile {}", profileId, it) }
    }

    /** The run already succeeded, so a balance read that fails only logs; the hourly job retries it. */
    private fun refreshBalance(ds: DataSource) {
        runCatching { balances.refreshAfterSync(ds.profileId, ds.kind) }
            .onFailure { log.warn("Balance refresh after sync failed for source {}", ds.id, it) }
    }

    private fun backfillFloor(): Instant? {
        val days = props.sync.maxBackfillDays
        return if (days > 0) Instant.now().minus(days, ChronoUnit.DAYS) else null
    }
}
