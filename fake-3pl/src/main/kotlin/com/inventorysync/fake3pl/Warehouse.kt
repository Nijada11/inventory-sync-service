package com.inventorysync.fake3pl

import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** The webhook payload. Same shape the inventory-service expects. */
data class StockUpdateEvent(
    val eventId: UUID,
    val sku: String,
    val warehouseCode: String,
    val quantity: Int,
    val occurredAt: Instant,
)

/** Full stock list, used by the shop's nightly reconciliation. */
data class StockList(val warehouseCode: String, val generatedAt: Instant, val items: List<StockItem>)
data class StockItem(val sku: String, val quantity: Int)

sealed interface OrderResult {
    data class Accepted(val event: StockUpdateEvent?) : OrderResult // event = null when it was a duplicate
    data class Rejected(val reason: String) : OrderResult
}

/**
 * The 3PL's own view of its stock, in memory. All methods are synchronized: simple and good enough
 * for a simulator (the real inventory-service is where we care about concurrency properly).
 */
@Component
class Warehouse(private val properties: Fake3plProperties, private val clock: Clock) {
    private val stock = properties.initialStock.associate { it.sku to it.quantity }.toMutableMap()
    private val activeOrders = mutableMapOf<UUID, Pair<String, Int>>() // orderId -> (sku, quantity)
    private val cancelledOrders = mutableSetOf<UUID>()

    @Synchronized
    fun snapshot(): Map<String, Int> = stock.toMap()

    @Synchronized
    fun stockList() = StockList(
        warehouseCode = properties.warehouseCode,
        generatedAt = Instant.now(clock).truncatedTo(ChronoUnit.MICROS),
        items = stock.entries.sortedBy { it.key }.map { StockItem(it.key, it.value) },
    )

    @Synchronized
    fun skus(): List<String> = stock.keys.toList()

    /** Changes stock by [delta] (never below 0) and returns the resulting snapshot event. */
    @Synchronized
    fun adjust(sku: String, delta: Int): StockUpdateEvent {
        stock[sku] = maxOf(0, (stock[sku] ?: 0) + delta)
        return eventFor(sku)
    }

    /** Idempotent: the same orderId twice is accepted once and changes stock once. */
    @Synchronized
    fun placeOrder(orderId: UUID, sku: String, quantity: Int): OrderResult {
        if (orderId in activeOrders || orderId in cancelledOrders) return OrderResult.Accepted(event = null)
        val available = stock[sku] ?: return OrderResult.Rejected("Unknown SKU '$sku'")
        if (available < quantity) return OrderResult.Rejected("Only $available of '$sku' available, $quantity requested")
        activeOrders[orderId] = sku to quantity
        return OrderResult.Accepted(adjust(sku, -quantity))
    }

    @Synchronized
    fun cancelOrder(orderId: UUID): OrderResult {
        if (orderId in cancelledOrders) return OrderResult.Accepted(event = null)
        val (sku, quantity) = activeOrders.remove(orderId) ?: return OrderResult.Rejected("Unknown order $orderId")
        cancelledOrders += orderId
        return OrderResult.Accepted(adjust(sku, +quantity))
    }

    private fun eventFor(sku: String) = StockUpdateEvent(
        eventId = UUID.randomUUID(),
        sku = sku,
        warehouseCode = properties.warehouseCode,
        quantity = stock.getValue(sku),
        // Postgres stores microseconds; truncating avoids two events looking "equal" after rounding.
        occurredAt = Instant.now(clock).truncatedTo(ChronoUnit.MICROS),
    )
}
