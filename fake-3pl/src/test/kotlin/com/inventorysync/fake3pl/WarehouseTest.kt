package com.inventorysync.fake3pl

import java.time.Clock
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class WarehouseTest {
    private val warehouse = Warehouse(
        Fake3plProperties(
            warehouseCode = "3PL-01",
            webhookUrl = "http://unused",
            initialStock = listOf(Fake3plProperties.InitialStock("SKU-1", 5)),
        ),
        Clock.systemUTC(),
    )

    @Test
    fun `the same order twice changes stock only once`() {
        val orderId = UUID.randomUUID()
        val first = warehouse.placeOrder(orderId, "SKU-1", 2)
        val second = warehouse.placeOrder(orderId, "SKU-1", 2)

        assertEquals(3, assertIs<OrderResult.Accepted>(first).event!!.quantity)
        assertNull(assertIs<OrderResult.Accepted>(second).event, "duplicate must not emit a stock change")
        assertEquals(3, warehouse.snapshot()["SKU-1"])
    }

    @Test
    fun `cancel returns stock once and is idempotent`() {
        val orderId = UUID.randomUUID()
        warehouse.placeOrder(orderId, "SKU-1", 2)
        warehouse.cancelOrder(orderId)
        warehouse.cancelOrder(orderId)
        assertEquals(5, warehouse.snapshot()["SKU-1"])
    }

    @Test
    fun `orders exceeding stock are rejected`() {
        assertIs<OrderResult.Rejected>(warehouse.placeOrder(UUID.randomUUID(), "SKU-1", 6))
        assertIs<OrderResult.Rejected>(warehouse.cancelOrder(UUID.randomUUID()))
    }
}
