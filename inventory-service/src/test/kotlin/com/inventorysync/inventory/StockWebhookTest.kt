package com.inventorysync.inventory

import com.inventorysync.inventory.sync.StockSyncService
import com.inventorysync.inventory.sync.StockUpdateEvent
import com.inventorysync.inventory.sync.SyncOutcome
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals

/** The 3PL misbehaves: duplicates, wrong order, unknown products. Our stock must stay correct. */
class StockWebhookTest : IntegrationTest() {

    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var stockSyncService: StockSyncService

    private val t0 = Instant.parse("2026-01-01T10:00:00Z")

    @Test
    fun `a snapshot sets the stock to the reported quantity`() {
        val (sku, warehouse) = givenStock(quantity = 5, external = true)

        send(UUID.randomUUID(), sku, warehouse, quantity = 42, occurredAt = t0)
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.outcome").value("APPLIED"))

        assertEquals(42, quantityOf(sku, warehouse))
    }

    @Test
    fun `a duplicate event is ignored even if its content differs`() {
        val (sku, warehouse) = givenStock(quantity = 5, external = true)
        val eventId = UUID.randomUUID()

        send(eventId, sku, warehouse, quantity = 10, occurredAt = t0).andExpect(jsonPath("$.outcome").value("APPLIED"))
        send(eventId, sku, warehouse, quantity = 99, occurredAt = t0.plusSeconds(60))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.outcome").value("DUPLICATE"))

        assertEquals(10, quantityOf(sku, warehouse))
    }

    @Test
    fun `an older event arriving after a newer one is ignored`() {
        val (sku, warehouse) = givenStock(quantity = 5, external = true)

        send(UUID.randomUUID(), sku, warehouse, quantity = 20, occurredAt = t0.plusSeconds(10))
            .andExpect(jsonPath("$.outcome").value("APPLIED"))
        // This one happened earlier but was delivered later (out of order).
        send(UUID.randomUUID(), sku, warehouse, quantity = 7, occurredAt = t0)
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.outcome").value("STALE"))

        assertEquals(20, quantityOf(sku, warehouse))
    }

    @Test
    fun `an event for a product without a stock row creates the row`() {
        val sku = givenProductOnly()
        val warehouse = givenExternalWarehouse()

        send(UUID.randomUUID(), sku, warehouse, quantity = 3, occurredAt = t0).andExpect(jsonPath("$.outcome").value("APPLIED"))

        assertEquals(3, quantityOf(sku, warehouse))
    }

    @Test
    fun `an event for an unknown SKU goes to the dead letter table`() {
        val warehouse = givenExternalWarehouse()
        val eventId = UUID.randomUUID()

        send(eventId, "NO-SUCH-SKU", warehouse, quantity = 3, occurredAt = t0)
            .andExpect(status().isOk) // the partner must not retry: retrying won't fix it
            .andExpect(jsonPath("$.outcome").value("DEAD_LETTERED"))

        val reason = jdbc.queryForObject(
            "select reason from dead_letters where source = 'WEBHOOK_3PL' and aggregate_id = ?", String::class.java, eventId,
        )
        assertEquals("Unknown SKU 'NO-SUCH-SKU'", reason)
    }

    @Test
    fun `a malformed event is rejected with 400`() {
        mockMvc.perform(post("/webhooks/3pl/stock").contentType(MediaType.APPLICATION_JSON).content("""{"sku":"X"}"""))
            .andExpect(status().isBadRequest)
    }

    @Test
    fun `the same event delivered 20 times concurrently is applied exactly once`() {
        val (sku, warehouse) = givenStock(quantity = 5, external = true)
        val event = StockUpdateEvent(UUID.randomUUID(), sku, warehouse, quantity = 77, occurredAt = t0)

        val executor = Executors.newFixedThreadPool(20)
        val start = CountDownLatch(1)
        val outcomes = try {
            (1..20).map { executor.submit(Callable { start.await(); stockSyncService.apply(event) }) }
                .also { start.countDown() }
                .map { it.get(30, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }

        assertEquals(1, outcomes.count { it == SyncOutcome.APPLIED })
        assertEquals(19, outcomes.count { it == SyncOutcome.DUPLICATE })
        assertEquals(77, quantityOf(sku, warehouse))
    }

    private fun send(eventId: UUID, sku: String, warehouseCode: String, quantity: Int, occurredAt: Instant) = mockMvc.perform(
        post("/webhooks/3pl/stock")
            .contentType(MediaType.APPLICATION_JSON)
            .content(
                """{"eventId":"$eventId","sku":"$sku","warehouseCode":"$warehouseCode","quantity":$quantity,"occurredAt":"$occurredAt"}""",
            ),
    )
}
