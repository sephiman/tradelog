// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.sync

import com.sephilabs.tradelog.common.errors.AppException
import com.sephilabs.tradelog.connector.ExchangeCredentials
import com.sephilabs.tradelog.datasource.DataSource
import com.sephilabs.tradelog.datasource.DataSourceRepository
import com.sephilabs.tradelog.datasource.DataSourceService
import com.sephilabs.tradelog.datasource.isSyncable
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.UUID

/** What one on-demand read across a profile's sources produced: rows per source, and the sources that failed. */
data class LiveRead<T>(val sources: List<DataSource>, val rows: List<Pair<DataSource, T>>, val failed: List<DataSource>)

/**
 * Reads live state (running bots, open positions) from every eligible source of a profile, on request.
 * One failing source is reported, not fatal, so the others still show. Nothing is stored.
 */
@Component
class LiveSourceReader(
    private val dataSources: DataSourceRepository,
    private val dataSourceService: DataSourceService,
    private val rateLimiter: ExchangeRateLimiter,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun <T> read(
        profileId: UUID,
        what: String,
        eligible: (DataSource) -> Boolean,
        fetch: (DataSource, ExchangeCredentials) -> List<T>,
    ): LiveRead<T> {
        val sources = dataSources.findAllByProfileIdOrderByCreatedAtAsc(profileId)
            .filter { it.isSyncable && !it.kind.isRetired() && eligible(it) }
        val rows = mutableListOf<Pair<DataSource, T>>()
        val failed = mutableListOf<DataSource>()
        for (source in sources) {
            runCatching {
                if (!rateLimiter.tryAcquire(source.kind)) throw AppException.tooManyRequests("SYNC_RATE_LIMITED")
                fetch(source, dataSourceService.credentialsOf(source))
            }
                .onSuccess { found -> rows += found.map { source to it } }
                .onFailure {
                    log.warn("Live {} read failed: profile={} source={} detail={}", what, profileId, source.id, it.message)
                    failed += source
                }
        }
        return LiveRead(sources, rows, failed)
    }
}
