// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.bots

import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@RestController
@RequestMapping("/api/profiles/{profileId}/bots")
class RunningBotController(private val service: RunningBotService) {

    /** Asks each bot venue now; the caller decides when, so there is no background polling. */
    @GetMapping("/running")
    fun running(@PathVariable profileId: UUID): RunningBotsDto = service.running(profileId)
}
