// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector

import java.math.BigDecimal
import java.time.Instant

enum class BotType { FUTURES_GRID, CROSS_FUTURES_GRID, SPOT_GRID }

/** NEUTRAL is a grid with no bias; BOTH runs a long and a short grid at once. */
enum class BotDirection { LONG, SHORT, NEUTRAL, BOTH }

/**
 * A bot still running, as the venue reports it right now. Money fields are null when the venue
 * does not report them for that bot type — never zero, which would read as a real figure.
 */
data class RunningBotRecord(
    val botId: String,
    val type: BotType,
    val symbol: Symbol,
    val direction: BotDirection,
    val startedAt: Instant,
    val investment: BigDecimal?,
    val profit: BigDecimal?,
    val gridProfit: BigDecimal?,
    val volume: BigDecimal?,
    val fees: BigDecimal?,
    val leverage: BigDecimal?,
    val currency: String,
    val name: String?,
)
