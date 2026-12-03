// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.backup

import com.sephilabs.tradelog.capital.CapitalRiskSettingsRepository
import com.sephilabs.tradelog.capital.CapitalService
import com.sephilabs.tradelog.capital.CapitalSnapshotRepository
import com.sephilabs.tradelog.capital.SnapshotFrequency
import com.sephilabs.tradelog.datasource.DataSourceRepository
import com.sephilabs.tradelog.identity.user.User
import com.sephilabs.tradelog.position.Position
import com.sephilabs.tradelog.position.PositionFillRepository
import com.sephilabs.tradelog.position.PositionRepository
import com.sephilabs.tradelog.position.PositionTagRepository
import com.sephilabs.tradelog.taxonomy.TagGroupRepository
import com.sephilabs.tradelog.taxonomy.TagRepository
import org.flywaydb.core.Flyway
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

/**
 * Assembles a [BackupEnvelope] for a single user. Read-only: it never touches credentials (those are
 * intentionally omitted) and produces a fully structural snapshot keyed by codes, not database ids.
 */
@Service
class ExportService(
    private val profiles: com.sephilabs.tradelog.profile.ProfileRepository,
    private val dataSources: DataSourceRepository,
    private val positions: PositionRepository,
    private val fills: PositionFillRepository,
    private val positionTags: PositionTagRepository,
    private val tagGroups: TagGroupRepository,
    private val tags: TagRepository,
    private val capitalSnapshots: CapitalSnapshotRepository,
    private val capitalRiskSettings: CapitalRiskSettingsRepository,
    private val flyway: Flyway,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Transactional(readOnly = true)
    fun export(user: User): BackupEnvelope {
        // Resolve the user's taxonomy once, and a tagId -> (groupCode, tagCode) lookup for positions.
        val groups = tagGroups.findAllByUserIdOrderBySortOrderAscNameAsc(user.id)
        val groupCodeById = groups.associate { it.id to it.code }
        val tagsByGroup = tags.findAllByGroupIdInOrderBySortOrderAscNameAsc(groups.map { it.id })
            .groupBy { it.groupId }
        val tagRefById: Map<UUID, BackupTagRef> = tagsByGroup.values.flatten().associate { tag ->
            tag.id to BackupTagRef(groupCode = groupCodeById.getValue(tag.groupId), tagCode = tag.code)
        }

        val taxonomy = BackupTaxonomy(
            groups = groups.map { g ->
                BackupTagGroup(
                    code = g.code,
                    name = g.name,
                    sortOrder = g.sortOrder,
                    tags = (tagsByGroup[g.id] ?: emptyList()).map { BackupTag(it.code, it.name, it.sortOrder, it.archivedAt) },
                )
            },
        )

        val backupProfiles = profiles.findAllByUserIdOrderByCreatedAtAsc(user.id).map { profile ->
            BackupProfile(
                name = profile.name,
                kind = profile.kind,
                strategyNote = profile.strategyNote,
                dataSources = dataSources.findAllByProfileIdOrderByCreatedAtAsc(profile.id).map { ds ->
                    val rows = positions.findAllByDataSourceIdOrderByClosedAtAsc(ds.id)
                    val positionIds = rows.map { it.id }
                    val fillsByPosition = fills.findAllByPositionIdIn(positionIds).groupBy { it.positionId }
                    val tagsByPosition = positionTags.findAllByIdPositionIdIn(positionIds)
                        .groupBy { it.id.positionId }
                    BackupDataSource(
                        kind = ds.kind,
                        label = ds.label,
                        status = ds.status,
                        cursor = ds.cursor,
                        lastSyncedAt = ds.lastSyncedAt,
                        syncFrom = ds.syncFrom,
                        positions = rows.map { p ->
                            toBackupPosition(p, fillsByPosition[p.id].orEmpty(), tagsByPosition[p.id].orEmpty(), tagRefById)
                        },
                    )
                },
                capital = toBackupCapital(profile.id),
            )
        }

        // Read-only, but a full data export is security-relevant.
        log.info(
            "backup_exported profiles={} dataSources={} positions={}",
            backupProfiles.size,
            backupProfiles.sumOf { it.dataSources.size },
            backupProfiles.sumOf { p -> p.dataSources.sumOf { it.positions.size } },
        )
        return BackupEnvelope(
            meta = BackupMeta(BACKUP_EXPORT_VERSION, schemaVersion(), Instant.now()),
            user = BackupUser(email = user.email, locale = user.locale, timeZone = user.timeZone),
            taxonomy = taxonomy,
            profiles = backupProfiles,
        )
    }

    /** Capital & risk settings plus the full capital history; null when the profile has neither. */
    private fun toBackupCapital(profileId: UUID): BackupCapital? {
        val risk = capitalRiskSettings.findById(profileId).orElse(null)
        val rows = capitalSnapshots.findAllByProfileIdOrderBySnapshotDateAscExchangeAsc(profileId)
        if (risk == null && rows.isEmpty()) return null
        return BackupCapital(
            riskPct1 = risk?.riskPct1 ?: CapitalService.DEFAULT_PCT_1,
            riskPct2 = risk?.riskPct2 ?: CapitalService.DEFAULT_PCT_2,
            snapshotFrequency = risk?.snapshotFrequency ?: SnapshotFrequency.DAILY,
            fetchExchangeBalances = risk?.fetchExchangeBalances ?: false,
            snapshots = rows.map { BackupCapitalSnapshot(it.exchange, it.snapshotDate, it.amount, it.source) },
        )
    }

    /** The latest applied Flyway migration, e.g. "V014" — informational metadata on the export. */
    private fun schemaVersion(): String =
        flyway.info().current()?.version?.toString()?.let { "V${it.padStart(3, '0')}" } ?: "unknown"

    private fun toBackupPosition(
        p: Position,
        fills: List<com.sephilabs.tradelog.position.PositionFill>,
        tags: List<com.sephilabs.tradelog.position.PositionTag>,
        tagRefById: Map<UUID, BackupTagRef>,
    ) = BackupPosition(
        externalId = p.externalId,
        source = p.source,
        exchange = p.exchange,
        symbolBase = p.symbolBase,
        symbolQuote = p.symbolQuote,
        side = p.side,
        openedAt = p.openedAt,
        closedAt = p.closedAt,
        qty = p.qty,
        entryPrice = p.entryPrice,
        exitPrice = p.exitPrice,
        realizedPnl = p.realizedPnl,
        netPnl = p.netPnl,
        fees = p.fees,
        funding = p.funding,
        pnlCurrency = p.pnlCurrency,
        kind = p.kind,
        volume = p.volume,
        leverage = p.leverage,
        investment = p.investment,
        note = p.note,
        raw = p.raw,
        deletedAt = p.deletedAt,
        editedAt = p.editedAt,
        fills = fills.sortedBy { it.seq }.map {
            BackupFill(it.seq, it.action, it.side, it.ts, it.price, it.qty, it.value, it.fee)
        },
        // A tag whose row somehow lost its taxonomy entry is dropped rather than exported dangling.
        tags = tags.mapNotNull { tagRefById[it.tagId] },
    )
}
