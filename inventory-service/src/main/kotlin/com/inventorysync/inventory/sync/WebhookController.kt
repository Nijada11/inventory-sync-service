package com.inventorysync.inventory.sync

import jakarta.validation.Valid
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.util.UUID

data class StockUpdateRequest(
    @field:NotNull val eventId: UUID?,
    @field:NotBlank val sku: String?,
    @field:NotBlank val warehouseCode: String?,
    @field:NotNull @field:Min(0) val quantity: Int?,
    @field:NotNull val occurredAt: Instant?,
)

data class WebhookResponse(val eventId: UUID, val outcome: SyncOutcome)

/**
 * Receives stock snapshots from the 3PL.
 *
 * Response codes matter, because the partner retries based on them:
 *  - 200: we have the event (applied, duplicate, stale or dead-lettered). Don't send it again.
 *  - 400: the payload is malformed. Retrying the same bytes won't help.
 *  - 5xx: something broke on our side (e.g. database down). The partner should retry later,
 *         and thanks to idempotency the retry is safe even if we had half-processed it.
 */
@RestController
class WebhookController(private val stockSyncService: StockSyncService) {

    @PostMapping("/webhooks/3pl/stock")
    fun stockUpdate(@Valid @RequestBody request: StockUpdateRequest): WebhookResponse {
        val event = StockUpdateEvent(
            eventId = request.eventId!!,
            sku = request.sku!!,
            warehouseCode = request.warehouseCode!!,
            quantity = request.quantity!!,
            occurredAt = request.occurredAt!!,
        )
        return WebhookResponse(event.eventId, stockSyncService.apply(event))
    }
}
