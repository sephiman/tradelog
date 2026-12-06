// SPDX-License-Identifier: AGPL-3.0-only
package com.sephilabs.tradelog.tax

import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@RestController
@RequestMapping("/api/profiles/{profileId}/taxes")
class TaxController(private val service: TaxService) {

    @GetMapping
    fun summary(@PathVariable profileId: UUID): TaxSummaryDto = service.summary(profileId)
}
