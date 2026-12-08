package com.inventorysync.inventory.sync

import com.inventorysync.inventory.catalog.ProductRepository
import com.inventorysync.inventory.catalog.WarehouseRepository
import com.inventorysync.inventory.common.OptimisticRetry
import com.inventorysync.inventory.deadletter.DeadLetterRepository
import com.inventorysync.inventory.deadletter.DeadLetterSource
import com.inventorysync.inventory.metrics.InventoryMetrics
import com.inventorysync.inventory.stock.StockRepository
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** A stock snapshot pushed by the 3PL: "at [occurredAt], [sku] in [warehouseCode] had [quantity] units". */
data class StockUpdateEvent(
    val eventId: UUID,
    val sku: String,
    val warehouseCode: String,
    val quantity: Int,
    val occurredAt: Instant,
)

enum class SyncOutcome {
    /** Stock was updated. */
    APPLIED,

    /** We already processed this eventId: ignored (idempotency). */
    DUPLICATE,

    /** A newer snapshot was already applied: ignored (ordering). */
    STALE,

    /** Can't be processed (e.g. unknown SKU): stored in dead_letters for a human to look at. */
    DEAD_LETTERED,
}

@Service
class StockSyncService(
    private val jdbc: JdbcTemplate,
    private val productRepository: ProductRepository,
    private val warehouseRepository: WarehouseRepository,
    private val stockRepository: StockRepository,
    private val deadLetters: DeadLetterRepository,
    private val transactionTemplate: TransactionTemplate,
    private val retry: OptimisticRetry,
    private val objectMapper: ObjectMapper,
    private val metrics: InventoryMetrics,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun apply(event: StockUpdateEvent): SyncOutcome {
        val outcome = retry.run("Stock update ${event.eventId}") {
            transactionTemplate.execute { applyInTransaction(event) }
        }
        // Recorded only after the commit, so a rolled-back attempt is never counted.
        metrics.webhookEvent(outcome.name.lowercase())
        log.info("3PL event {} ({} {}={} at {}): {}", event.eventId, event.warehouseCode, event.sku, event.quantity, event.occurredAt, outcome)
        return outcome
    }

    private fun applyInTransaction(event: StockUpdateEvent): SyncOutcome {
        // 1. IDEMPOTENCY. Record the event id first. If it is already there, the insert does nothing
        //    and we know it is a duplicate. Because this insert is part of the same transaction as the
        //    stock change, the two are atomic: if anything below fails, the event id is rolled back
        //    too, and a redelivery of the event will be processed normally.
        //    If two copies arrive at the same moment, the second insert waits for the first
        //    transaction (primary key lock) and then sees the conflict: still exactly-once.
        val firstTime = jdbc.update(
            "insert into processed_events (event_id, source, received_at) values (?, '3PL', ?) on conflict do nothing",
            event.eventId, Timestamp.from(Instant.now(clock)),
        ) == 1
        if (!firstTime) return SyncOutcome.DUPLICATE

        // 2. VALIDATION against our data. Retrying would not fix an unknown SKU, so we don't make the
        //    partner retry (we answer 200) but keep the event in dead_letters so nothing is lost.
        val product = productRepository.findBySku(event.sku)
        val warehouse = warehouseRepository.findByCode(event.warehouseCode)
        if (product == null || warehouse == null || !warehouse.external) {
            val reason = when {
                product == null -> "Unknown SKU '${event.sku}'"
                warehouse == null -> "Unknown warehouse '${event.warehouseCode}'"
                else -> "Warehouse '${event.warehouseCode}' is not managed by the 3PL"
            }
            deadLetters.add(DeadLetterSource.WEBHOOK_3PL, "STOCK_UPDATE", event.eventId, objectMapper.writeValueAsString(event), reason, attempts = 1)
            return SyncOutcome.DEAD_LETTERED
        }

        // 3. ORDERING. Stock.applySnapshot ignores snapshots older than the last one applied.
        stockRepository.insertIfMissing(product.id!!, warehouse.id!!)
        val stock = stockRepository.findBySkuAndWarehouseCode(event.sku, event.warehouseCode)!!
        return if (stock.applySnapshot(event.quantity, event.occurredAt)) SyncOutcome.APPLIED else SyncOutcome.STALE
    }
}
