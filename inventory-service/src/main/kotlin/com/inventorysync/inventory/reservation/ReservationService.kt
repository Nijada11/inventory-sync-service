package com.inventorysync.inventory.reservation

import com.inventorysync.inventory.common.ConcurrentUpdateException
import com.inventorysync.inventory.common.InsufficientStockException
import com.inventorysync.inventory.common.NotFoundException
import com.inventorysync.inventory.common.OptimisticRetry
import com.inventorysync.inventory.metrics.InventoryMetrics
import com.inventorysync.inventory.outbox.OutboxMessageType
import com.inventorysync.inventory.outbox.OutboxRepository
import com.inventorysync.inventory.stock.StockId
import com.inventorysync.inventory.stock.StockRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** What the service returns: plain data, built inside the transaction (no lazy-loading outside it). */
data class ReservationView(
    val id: UUID,
    val sku: String,
    val warehouseCode: String,
    val quantity: Int,
    val status: ReservationStatus,
    val createdAt: Instant,
    val cancelledAt: Instant?,
)

@Service
class ReservationService(
    private val stockRepository: StockRepository,
    private val reservationRepository: ReservationRepository,
    private val transactionTemplate: TransactionTemplate,
    private val retry: OptimisticRetry,
    private val outbox: OutboxRepository,
    private val metrics: InventoryMetrics,
    private val clock: Clock,
) {
    /**
     * Reserve [quantity] units. Flow per attempt (one DB transaction each):
     *  1. read the stock row (and its version)
     *  2. check + decrease quantity in memory (Stock.reserve throws if not enough)
     *  3. insert the reservation
     *  4. commit -> Hibernate runs "update stock ... where ... and version = ?"
     *     -> if 0 rows were updated, someone else was faster: retry from step 1.
     *
     * If the stock is in the 3PL's warehouse we also write an "ORDER_PLACED" outbox message in the
     * SAME transaction. Either both the reservation and the message are saved, or neither is.
     */
    fun reserve(sku: String, warehouseCode: String, quantity: Int): ReservationView {
        val reservationId = UUID.randomUUID()
        val view = try {
            reserveWithRetry(reservationId, sku, warehouseCode, quantity)
        } catch (e: InsufficientStockException) {
            metrics.reservation("insufficient_stock")
            throw e
        } catch (e: ConcurrentUpdateException) {
            metrics.reservation("conflict")
            throw e
        }
        metrics.reservation("reserved")
        return view
    }

    private fun reserveWithRetry(reservationId: UUID, sku: String, warehouseCode: String, quantity: Int): ReservationView =
        retry.run("Reservation of $sku") {
            inTransaction {
                val stock = stockRepository.findBySkuAndWarehouseCode(sku, warehouseCode)
                    ?: throw NotFoundException("No stock of SKU '$sku' in warehouse '$warehouseCode'")
                stock.reserve(quantity)
                val reservation = Reservation(
                    id = reservationId,
                    product = stock.product,
                    warehouse = stock.warehouse,
                    quantity = quantity,
                    createdAt = Instant.now(clock),
                )
                reservationRepository.save(reservation)
                if (stock.warehouse.external) {
                    outbox.enqueue(
                        OutboxMessageType.ORDER_PLACED,
                        aggregateId = reservationId,
                        payload = mapOf("orderId" to reservationId, "sku" to sku, "quantity" to quantity),
                    )
                }
                reservation.toView()
            }
        }

    /**
     * Cancel is idempotent: cancelling an already cancelled reservation returns it unchanged,
     * so a client that retries a timed-out cancel request never gets the stock back twice.
     * The @Version on Reservation protects against two cancels racing each other.
     */
    fun cancel(id: UUID): ReservationView = retry.run("Cancellation of $id") {
        inTransaction {
            val reservation = findOrThrow(id)
            if (reservation.status == ReservationStatus.ACTIVE) {
                val stockId = StockId(reservation.product.id!!, reservation.warehouse.id!!)
                val stock = stockRepository.findById(stockId).orElseThrow {
                    IllegalStateException("Stock row $stockId missing for reservation $id")
                }
                reservation.cancel(Instant.now(clock))
                stock.release(reservation.quantity)
                if (reservation.warehouse.external) {
                    outbox.enqueue(OutboxMessageType.ORDER_CANCELLED, aggregateId = id, payload = mapOf("orderId" to id))
                }
            }
            reservation.toView()
        }
    }

    fun get(id: UUID): ReservationView = inTransaction { findOrThrow(id).toView() }

    private fun findOrThrow(id: UUID) =
        reservationRepository.findById(id).orElseThrow { NotFoundException("Reservation $id not found") }

    private fun <T : Any> inTransaction(block: () -> T): T = transactionTemplate.execute { block() }

    private fun Reservation.toView() = ReservationView(
        id = id,
        sku = product.sku,
        warehouseCode = warehouse.code,
        quantity = quantity,
        status = status,
        createdAt = createdAt,
        cancelledAt = cancelledAt,
    )
}
