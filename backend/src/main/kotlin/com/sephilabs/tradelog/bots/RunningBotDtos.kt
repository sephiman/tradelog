// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.bots

import com.fasterxml.jackson.annotation.JsonFormat
import com.sephilabs.tradelog.connector.BotDirection
import com.sephilabs.tradelog.connector.BotType
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/** What a profile's bot venues report right now; [sources] is 0 when it has none, so the card can stay hidden. */
data class RunningBotsDto(
    val fetchedAt: Instant,
    val sources: Int,
    val bots: List<RunningBotDto>,
    /** Labels of the sources whose read failed; their bots are missing from [bots]. */
    val failedSources: List<String>,
)

data class RunningBotDto(
    val botId: String,
    val sourceId: UUID,
    val sourceLabel: String,
    val exchange: String,
    val type: BotType,
    val symbol: String,
    val direction: BotDirection,
    val startedAt: Instant,
    val name: String?,
    val currency: String,
    @JsonFormat(shape = JsonFormat.Shape.STRING) val investment: BigDecimal?,
    @JsonFormat(shape = JsonFormat.Shape.STRING) val profit: BigDecimal?,
    @JsonFormat(shape = JsonFormat.Shape.STRING) val gridProfit: BigDecimal?,
    @JsonFormat(shape = JsonFormat.Shape.STRING) val volume: BigDecimal?,
    @JsonFormat(shape = JsonFormat.Shape.STRING) val fees: BigDecimal?,
    @JsonFormat(shape = JsonFormat.Shape.STRING) val leverage: BigDecimal?,
)
