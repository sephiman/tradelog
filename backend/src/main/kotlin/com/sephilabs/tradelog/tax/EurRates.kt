// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.tax

import com.sephilabs.tradelog.benchmark.YahooChartClient
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.MathContext
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.TreeMap

/** Daily EUR/USD closes (USD per EUR); USDT is treated as USD like the rest of the app. */
interface EurRateSource {
    fun usdPerEur(from: LocalDate, to: LocalDate): TreeMap<LocalDate, BigDecimal>
}

@Component
class YahooEurRateSource(private val yahoo: YahooChartClient) : EurRateSource {
    @Volatile private var cached: Triple<LocalDate, Instant, TreeMap<LocalDate, BigDecimal>>? = null

    override fun usdPerEur(from: LocalDate, to: LocalDate): TreeMap<LocalDate, BigDecimal> {
        cached?.let { (start, at, series) ->
            if (!start.isAfter(from) && at.isAfter(Instant.now().minus(CACHE_HOURS, ChronoUnit.HOURS))) return series
        }
        val series = TreeMap(yahoo.dailyCloses(SYMBOL, from, to).associate { it.date to it.close })
        cached = Triple(from, Instant.now(), series)
        return series
    }

    companion object {
        const val SYMBOL = "EURUSD=X"
        const val CACHE_HOURS = 6L
    }
}

/** Converts USD to EUR with the latest close at/before a day, falling back to the first known close. */
class EurConverter(private val usdPerEur: TreeMap<LocalDate, BigDecimal>) {
    val isEmpty: Boolean get() = usdPerEur.isEmpty()

    fun rateOn(day: LocalDate): BigDecimal? = (usdPerEur.floorEntry(day) ?: usdPerEur.ceilingEntry(day))?.value

    fun toEur(usd: BigDecimal, day: LocalDate): BigDecimal? = rateOn(day)?.let { usd.divide(it, MathContext.DECIMAL64) }
}
