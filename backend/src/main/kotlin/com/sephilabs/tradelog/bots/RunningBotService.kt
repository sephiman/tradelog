// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.bots

import com.sephilabs.tradelog.common.errors.AppException
import com.sephilabs.tradelog.connector.ConnectorRegistry
import com.sephilabs.tradelog.connector.RunningBotRecord
import com.sephilabs.tradelog.datasource.DataSource
import com.sephilabs.tradelog.datasource.DataSourceRepository
import com.sephilabs.tradelog.datasource.DataSourceService
import com.sephilabs.tradelog.datasource.isSyncable
import com.sephilabs.tradelog.sync.ExchangeRateLimiter
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.time.Instant
import java.util.UUID

/** Reads the bots still running on a profile's bot venues, on request only: nothing is stored or polled. */
@Service
class RunningBotService(
    private val dataSources: DataSourceRepository,
    private val dataSourceService: DataSourceService,
    private val registry: ConnectorRegistry,
    private val rateLimiter: ExchangeRateLimiter,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun running(profileId: UUID): RunningBotsDto {
        val sources = dataSources.findAllByProfileIdOrderByCreatedAtAsc(profileId)
            .filter { it.isSyncable && !it.kind.isRetired() && registry.runningBots(it.kind) != null }
        val bots = mutableListOf<RunningBotDto>()
        val failed = mutableListOf<String>()
        for (source in sources) {
            runCatching { read(source) }
                .onSuccess { records -> bots += records.map { it.toDto(source) } }
                .onFailure {
                    log.warn("Running-bot read failed: profile={} source={} detail={}", profileId, source.id, it.message)
                    failed += source.label
                }
        }
        return RunningBotsDto(
            fetchedAt = Instant.now(),
            sources = sources.size,
            bots = bots.sortedBy { it.startedAt },
            failedSources = failed,
        )
    }

    private fun read(source: DataSource): List<RunningBotRecord> {
        if (!rateLimiter.tryAcquire(source.kind)) throw AppException.tooManyRequests("SYNC_RATE_LIMITED")
        val connector = registry.runningBots(source.kind) ?: return emptyList()
        return connector.fetchRunningBots(dataSourceService.credentialsOf(source))
    }

    private fun RunningBotRecord.toDto(source: DataSource) = RunningBotDto(
        botId = botId,
        sourceId = source.id,
        sourceLabel = source.label,
        exchange = source.kind.venueLabel ?: source.label,
        type = type,
        symbol = "${symbol.base}/${symbol.quote}",
        direction = direction,
        startedAt = startedAt,
        name = name,
        currency = currency,
        investment = investment,
        profit = profit,
        gridProfit = gridProfit,
        volume = volume,
        fees = fees,
        leverage = leverage,
    )
}
