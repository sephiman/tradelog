// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.bots

import com.sephilabs.tradelog.connector.ConnectorRegistry
import com.sephilabs.tradelog.connector.RunningBotRecord
import com.sephilabs.tradelog.datasource.DataSource
import com.sephilabs.tradelog.sync.LiveSourceReader
import org.springframework.stereotype.Service
import java.time.Instant
import java.util.UUID

/** Reads the bots still running on a profile's bot venues, on request only: nothing is stored or polled. */
@Service
class RunningBotService(
    private val registry: ConnectorRegistry,
    private val reader: LiveSourceReader,
) {
    fun running(profileId: UUID): RunningBotsDto {
        val read = reader.read(
            profileId,
            what = "running-bot",
            eligible = { registry.runningBots(it.kind) != null },
            fetch = { source, creds -> registry.runningBots(source.kind)?.fetchRunningBots(creds).orEmpty() },
        )
        return RunningBotsDto(
            fetchedAt = Instant.now(),
            sources = read.sources.size,
            bots = read.rows.map { (source, bot) -> bot.toDto(source) }.sortedBy { it.startedAt },
            failedSources = read.failed.map { it.label },
        )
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
