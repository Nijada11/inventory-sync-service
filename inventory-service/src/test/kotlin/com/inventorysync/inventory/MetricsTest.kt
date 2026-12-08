package com.inventorysync.inventory

import com.inventorysync.inventory.common.InsufficientStockException
import com.inventorysync.inventory.reservation.ReservationService
import com.inventorysync.inventory.sync.StockSyncService
import com.inventorysync.inventory.sync.StockUpdateEvent
import io.micrometer.core.instrument.MeterRegistry
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Metrics are part of the product: if a counter silently stops counting, the alert never fires. */
class MetricsTest : IntegrationTest() {

    @Autowired
    lateinit var meterRegistry: MeterRegistry

    @Autowired
    lateinit var stockSyncService: StockSyncService

    @Autowired
    lateinit var reservationService: ReservationService

    @Test
    fun `webhook outcomes are counted, and dead letters count as failed events`() {
        val (sku, warehouse) = givenStock(quantity = 1, external = true)
        val event = StockUpdateEvent(UUID.randomUUID(), sku, warehouse, 5, Instant.now())
        val before = snapshot()

        stockSyncService.apply(event)
        stockSyncService.apply(event)
        stockSyncService.apply(event.copy(eventId = UUID.randomUUID(), sku = "UNKNOWN"))

        val after = snapshot()
        assertEquals(1.0, after.getValue("applied") - before.getValue("applied"))
        assertEquals(1.0, after.getValue("duplicate") - before.getValue("duplicate"))
        assertEquals(1.0, after.getValue("dead_lettered") - before.getValue("dead_lettered"))
        assertEquals(1.0, after.getValue("failed") - before.getValue("failed"))
    }

    @Test
    fun `reservation outcomes are counted`() {
        val (sku, warehouse) = givenStock(quantity = 1)
        val reserved = counter("inventory.reservations", "outcome", "reserved")
        val insufficient = counter("inventory.reservations", "outcome", "insufficient_stock")

        reservationService.reserve(sku, warehouse, 1)
        assertFailsWith<InsufficientStockException> { reservationService.reserve(sku, warehouse, 1) }

        assertEquals(reserved + 1, counter("inventory.reservations", "outcome", "reserved"))
        assertEquals(insufficient + 1, counter("inventory.reservations", "outcome", "insufficient_stock"))
    }

    private fun snapshot() = mapOf(
        "applied" to counter("inventory.webhook.events", "outcome", "applied"),
        "duplicate" to counter("inventory.webhook.events", "outcome", "duplicate"),
        "dead_lettered" to counter("inventory.webhook.events", "outcome", "dead_lettered"),
        "failed" to counter("inventory.failed.events", "type", "webhook_dead_lettered"),
    )

    private fun counter(name: String, tag: String, value: String) = meterRegistry.get(name).tag(tag, value).counter().count()
}
