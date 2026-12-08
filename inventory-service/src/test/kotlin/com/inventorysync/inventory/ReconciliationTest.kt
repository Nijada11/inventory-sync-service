package com.inventorysync.inventory

import com.inventorysync.inventory.metrics.InventoryMetrics
import com.inventorysync.inventory.reconciliation.DifferenceKind
import com.inventorysync.inventory.reconciliation.ReconciliationService
import com.inventorysync.inventory.reservation.ReservationService
import io.micrometer.core.instrument.MeterRegistry
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ReconciliationTest : IntegrationTest() {

    @Autowired
    lateinit var reconciliation: ReconciliationService

    @Autowired
    lateinit var reservationService: ReservationService

    @Autowired
    lateinit var meterRegistry: MeterRegistry

    @Autowired
    lateinit var mockMvc: MockMvc

    @BeforeEach
    fun reset() {
        jdbc.update("delete from outbox_messages")
        threePl.reset()
    }

    @Test
    fun `no differences when both sides agree`() {
        val (sku, warehouse) = givenStock(quantity = 10, external = true)
        threePlReports(warehouse, sku to 10)

        val report = reconciliation.run()

        assertEquals("SUCCEEDED", report.status)
        assertEquals(1, report.itemsChecked)
        assertEquals(emptyList(), report.differences)
    }

    @Test
    fun `a quantity mismatch is reported`() {
        val (sku, warehouse) = givenStock(quantity = 10, external = true)
        threePlReports(warehouse, sku to 7)

        val difference = reconciliation.run().differences.single()

        assertEquals(DifferenceKind.QUANTITY_MISMATCH, difference.kind)
        assertEquals(10, difference.ourQuantity)
        assertEquals(7, difference.theirQuantity)
        assertEquals(-3, difference.difference)
    }

    @Test
    fun `SKUs that only one side knows are reported`() {
        val (ourOnly, warehouse) = givenStock(quantity = 4, external = true)
        val theirOnly = givenProductOnly()
        threePlReports(warehouse, theirOnly to 6)

        val kinds = reconciliation.run().differences.associate { it.sku to it.kind }

        assertEquals(mapOf(ourOnly to DifferenceKind.MISSING_AT_3PL, theirOnly to DifferenceKind.MISSING_HERE), kinds)
    }

    @Test
    fun `a reservation the 3PL has not received yet is not a difference`() {
        val (sku, warehouse) = givenStock(quantity = 10, external = true)
        reservationService.reserve(sku, warehouse, quantity = 3) // we now have 7; the order sits in the outbox
        threePlReports(warehouse, sku to 10)                      // the 3PL still says 10

        val report = reconciliation.run()

        assertEquals(emptyList(), report.differences, "10 = 7 + 3 pending: explained by the outbox")
    }

    @Test
    fun `a SKU updated after the 3PL generated its list is skipped`() {
        val (sku, warehouse) = givenStock(quantity = 10, external = true)
        jdbc.update("update stock set last_synced_at = ? where quantity = 10 and last_synced_at is null and product_id = (select id from products where sku = ?)",
            java.sql.Timestamp.from(Instant.parse("2026-06-01T12:00:00Z")), sku)
        threePlReports(warehouse, sku to 3, generatedAt = Instant.parse("2026-06-01T11:59:00Z"))

        val report = reconciliation.run()

        assertEquals(1, report.itemsSkipped)
        assertEquals(emptyList(), report.differences)
    }

    @Test
    fun `when the 3PL is unreachable the run is recorded as failed`() {
        threePl.respondWith(503)

        val report = reconciliation.run()

        assertEquals("FAILED", report.status)
        assertNotNull(report.error)
    }

    @Test
    fun `the result is exposed as a metric and through the admin API`() {
        val (sku, warehouse) = givenStock(quantity = 10, external = true)
        threePlReports(warehouse, sku to 8)

        mockMvc.perform(post("/admin/reconciliations"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.differences[0].sku").value(sku))
            .andExpect(jsonPath("$.differences[0].difference").value(-2))
        mockMvc.perform(get("/admin/reconciliations/latest"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.differences.length()").value(1))

        assertEquals(1.0, meterRegistry.get("inventory.reconciliation.differences").gauge().value())
        assertTrue(meterRegistry.get("inventory.reconciliation.last.success.timestamp").gauge().value() > 0)
    }

    private fun threePlReports(warehouseCode: String, vararg items: Pair<String, Int>, generatedAt: Instant = Instant.now()) {
        val json = items.joinToString(",") { (sku, quantity) -> """{"sku":"$sku","quantity":$quantity}""" }
        threePl.stockListJson = """{"warehouseCode":"$warehouseCode","generatedAt":"$generatedAt","items":[$json]}"""
    }
}
