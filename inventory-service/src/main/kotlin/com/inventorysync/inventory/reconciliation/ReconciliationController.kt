package com.inventorysync.inventory.reconciliation

import com.inventorysync.inventory.common.NotFoundException
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController

/** Lets an operator run the reconciliation on demand and read the latest report. */
@RestController
class ReconciliationController(private val reconciliationService: ReconciliationService) {

    @PostMapping("/admin/reconciliations")
    fun runNow(): ReconciliationReport = reconciliationService.run()

    @GetMapping("/admin/reconciliations/latest")
    fun latest(): ReconciliationReport =
        reconciliationService.latest() ?: throw NotFoundException("No reconciliation has run yet")
}
