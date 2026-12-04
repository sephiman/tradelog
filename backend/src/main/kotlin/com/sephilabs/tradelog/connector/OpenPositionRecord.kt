// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.connector

import com.sephilabs.tradelog.position.PositionSide
import java.math.BigDecimal
import java.time.Instant

/**
 * A futures position open right now, as the venue reports it. [qty] is in BASE units (contracts
 * already scaled), always positive; [side] carries the direction. [unrealizedPnl] is the venue's own
 * mark-to-market figure in [currency]. Fields the venue does not report are null, never zero.
 */
data class OpenPositionRecord(
    val symbol: Symbol,
    val side: PositionSide,
    val qty: BigDecimal,
    val entryPrice: BigDecimal?,
    val markPrice: BigDecimal?,
    val unrealizedPnl: BigDecimal?,
    val leverage: BigDecimal?,
    /** Margin backing the position (initial / isolated margin), in [currency]. */
    val margin: BigDecimal?,
    val liquidationPrice: BigDecimal?,
    val openedAt: Instant?,
    val currency: String,
)
