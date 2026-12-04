// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.openposition

import com.sephilabs.tradelog.connector.ConnectorRegistry
import com.sephilabs.tradelog.connector.OpenPositionRecord
import com.sephilabs.tradelog.datasource.DataSource
import com.sephilabs.tradelog.sync.LiveSourceReader
import org.springframework.stereotype.Service
import java.time.Instant
import java.util.UUID

/** Reads the futures positions open now on a profile's venues, on request only: nothing is stored or polled. */
@Service
class OpenPositionService(
    private val registry: ConnectorRegistry,
    private val reader: LiveSourceReader,
) {
    fun open(profileId: UUID): OpenPositionsDto {
        val read = reader.read(
            profileId,
            what = "open-position",
            eligible = { registry.openPositions(it.kind) != null },
            fetch = { source, creds -> registry.openPositions(source.kind)?.fetchOpenPositions(creds).orEmpty() },
        )
        return OpenPositionsDto(
            fetchedAt = Instant.now(),
            sources = read.sources.size,
            positions = read.rows.map { (source, position) -> position.toDto(source) }
                .sortedWith(compareBy({ it.exchange }, { it.symbol })),
            failedSources = read.failed.map { it.label },
        )
    }

    private fun OpenPositionRecord.toDto(source: DataSource) = OpenPositionDto(
        sourceId = source.id,
        sourceLabel = source.label,
        exchange = source.kind.venueLabel ?: source.label,
        symbol = "${symbol.base}/${symbol.quote}",
        side = side,
        openedAt = openedAt,
        currency = currency,
        qty = qty,
        entryPrice = entryPrice,
        markPrice = markPrice,
        unrealizedPnl = unrealizedPnl,
        leverage = leverage,
        margin = margin,
        liquidationPrice = liquidationPrice,
    )
}
