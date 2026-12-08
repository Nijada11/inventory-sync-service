package com.inventorysync.inventory

import com.inventorysync.inventory.common.InsufficientStockException
import com.inventorysync.inventory.reservation.ReservationService
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The race we must win: many customers try to buy the same item at the same moment.
 *
 * Without locking, every thread could read "quantity = 1", each subtract 1 in memory and
 * write back 0. All of them would think they succeeded: we would sell 50 sneakers we don't have.
 */
class ReservationConcurrencyTest : IntegrationTest() {

    @Autowired
    lateinit var reservationService: ReservationService

    @Test
    fun `50 threads race for the last item and exactly one wins`() {
        val (sku, warehouse) = givenStock(quantity = 1)

        val results = raceReservations(threads = 50) { reservationService.reserve(sku, warehouse, quantity = 1) }

        assertEquals(1, results.successes, "exactly one order may get the last item")
        assertEquals(49, results.insufficientStock, "everyone else must be told the item is sold out")
        assertEquals(0, results.otherErrors.size, "unexpected errors: ${results.otherErrors}")
        assertEquals(0, quantityOf(sku, warehouse))
        assertEquals(1, reservationCount(sku))
    }

    @Test
    fun `under heavy contention stock is never oversold`() {
        val (sku, warehouse) = givenStock(quantity = 10)

        val results = raceReservations(threads = 50) { reservationService.reserve(sku, warehouse, quantity = 1) }

        // We don't assert "exactly 10 succeed": a request may give up after its retries
        // (ConcurrentUpdateException). We assert the invariant that really matters:
        // units sold + units left == units we had, and we never sold more than we had.
        assertTrue(results.successes <= 10)
        assertEquals(10 - results.successes, quantityOf(sku, warehouse))
        assertEquals(results.successes, reservationCount(sku))
        assertTrue(results.otherErrors.all { it is com.inventorysync.inventory.common.ConcurrentUpdateException }, "${results.otherErrors}")
    }

    @Test
    fun `cancelling the same reservation concurrently returns the stock only once`() {
        val (sku, warehouse) = givenStock(quantity = 5)
        val reservation = reservationService.reserve(sku, warehouse, quantity = 3)
        assertEquals(2, quantityOf(sku, warehouse))

        val results = raceReservations(threads = 20) { reservationService.cancel(reservation.id) }

        assertEquals(20, results.successes, "cancel is idempotent, so every call succeeds")
        assertEquals(5, quantityOf(sku, warehouse), "but the 3 units come back exactly once")
    }

    private data class RaceResults(val successes: Int, val insufficientStock: Int, val otherErrors: List<Throwable>)

    /**
     * Starts [threads] threads that all wait at a latch (a "starting gate") and then run [action]
     * at the same moment. This maximises the chance that they really overlap.
     */
    private fun raceReservations(threads: Int, action: () -> Any): RaceResults {
        val executor = Executors.newFixedThreadPool(threads)
        val ready = CountDownLatch(threads)
        val start = CountDownLatch(1)
        try {
            val futures = (1..threads).map {
                executor.submit(Callable {
                    ready.countDown()
                    start.await()
                    action()
                })
            }
            ready.await(10, TimeUnit.SECONDS)
            start.countDown() // open the gate

            var successes = 0
            var insufficient = 0
            val others = mutableListOf<Throwable>()
            futures.forEach { future ->
                try {
                    future.get(30, TimeUnit.SECONDS)
                    successes++
                } catch (e: ExecutionException) {
                    when (val cause = e.cause!!) {
                        is InsufficientStockException -> insufficient++
                        else -> others += cause
                    }
                }
            }
            return RaceResults(successes, insufficient, others)
        } finally {
            executor.shutdownNow()
        }
    }
}
