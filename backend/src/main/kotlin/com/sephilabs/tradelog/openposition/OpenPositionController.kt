// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.openposition

import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@RestController
@RequestMapping("/api/profiles/{profileId}/open-positions")
class OpenPositionController(private val service: OpenPositionService) {

    /** Asks each venue now; the caller decides when, so there is no background polling. */
    @GetMapping
    fun open(@PathVariable profileId: UUID): OpenPositionsDto = service.open(profileId)
}
