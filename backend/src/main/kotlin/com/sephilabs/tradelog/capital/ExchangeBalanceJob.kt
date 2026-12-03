// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.capital

import com.sephilabs.tradelog.config.AppProperties
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/** Hourly: reads due venue balances for every profile that opted in; failed venues retry next hour. */
@Component
class ExchangeBalanceJob(
    private val settings: CapitalRiskSettingsRepository,
    private val balances: ExchangeBalanceService,
    private val props: AppProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(cron = "\${app.capital.balance.cron:0 10 * * * *}")
    fun run() {
        if (!props.capital.balance.enabled) return
        for (profileId in settings.findAllByFetchExchangeBalancesTrue().map { it.profileId }) {
            runCatching { balances.fetchDue(profileId) }
                .onFailure { log.warn("Exchange balance read failed for profile {}", profileId, it) }
        }
    }
}
