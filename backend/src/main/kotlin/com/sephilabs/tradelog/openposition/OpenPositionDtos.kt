// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.openposition

import com.fasterxml.jackson.annotation.JsonFormat
import com.sephilabs.tradelog.position.PositionSide
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/** What a profile's futures venues report as open right now; [sources] is 0 when none can report it. */
data class OpenPositionsDto(
    val fetchedAt: Instant,
    val sources: Int,
    val positions: List<OpenPositionDto>,
    /** Labels of the sources whose read failed; their positions are missing from [positions]. */
    val failedSources: List<String>,
)

data class OpenPositionDto(
    val sourceId: UUID,
    val sourceLabel: String,
    val exchange: String,
    val symbol: String,
    val side: PositionSide,
    val openedAt: Instant?,
    val currency: String,
    @JsonFormat(shape = JsonFormat.Shape.STRING) val qty: BigDecimal,
    @JsonFormat(shape = JsonFormat.Shape.STRING) val entryPrice: BigDecimal?,
    @JsonFormat(shape = JsonFormat.Shape.STRING) val markPrice: BigDecimal?,
    @JsonFormat(shape = JsonFormat.Shape.STRING) val unrealizedPnl: BigDecimal?,
    @JsonFormat(shape = JsonFormat.Shape.STRING) val leverage: BigDecimal?,
    @JsonFormat(shape = JsonFormat.Shape.STRING) val margin: BigDecimal?,
    @JsonFormat(shape = JsonFormat.Shape.STRING) val liquidationPrice: BigDecimal?,
)
