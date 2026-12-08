package com.inventorysync.inventory

import com.inventorysync.inventory.outbox.OutboxDispatcher
import com.inventorysync.inventory.reservation.ReservationService
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import tools.jackson.databind.ObjectMapper
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Sending reservations to the 3PL, which is sometimes down or rejects messages. */
class OutboxDispatcherTest : IntegrationTest() {

    @Autowired
    lateinit var reservationService: ReservationService

    @Autowired
    lateinit var dispatcher: OutboxDispatcher

    @Autowired
    lateinit var objectMapper: ObjectMapper

    @BeforeEach
    fun cleanQueue() {
        // Tests run one after another and share the database; start each with an empty queue.
        jdbc.update("delete from outbox_messages")
        threePl.reset()
    }

    @Test
    fun `a reservation in a 3PL warehouse is sent to the 3PL`() {
        val (sku, warehouse) = givenStock(quantity = 5, external = true)
        val reservation = reservationService.reserve(sku, warehouse, quantity = 2)
        assertEquals(1, pendingMessages(reservation.id), "written to the outbox in the same transaction")

        dispatcher.dispatchDue()

        val request = threePl.requests.single()
        assertEquals("/orders", request.path)
        val body = objectMapper.readTree(request.body)
        assertEquals(reservation.id.toString(), body["orderId"].asString())
        assertEquals(sku, body["sku"].asString())
        assertEquals(2, body["quantity"].asInt())
        assertEquals(0, pendingMessages(reservation.id), "delivered messages are removed")
    }

    @Test
    fun `reservations in our own warehouse are not sent`() {
        val (sku, warehouse) = givenStock(quantity = 5, external = false)
        val reservation = reservationService.reserve(sku, warehouse, quantity = 1)
        assertEquals(0, pendingMessages(reservation.id))
    }

    @Test
    fun `when the 3PL is down the message is retried later with growing waits`() {
        val (sku, warehouse) = givenStock(quantity = 5, external = true)
        val reservation = reservationService.reserve(sku, warehouse, quantity = 1)
        threePl.respondWith(503)

        dispatcher.dispatchDue()

        assertEquals(1, pendingMessages(reservation.id), "still in the outbox")
        assertEquals(1, attemptsOf(reservation.id))
        assertTrue(secondsUntilNextAttempt(reservation.id) > 1, "not retried immediately: we back off")

        dispatcher.dispatchDue()
        assertEquals(1, threePl.requests.size, "not due yet, so nothing was sent")

        makeDueNow()
        dispatcher.dispatchDue() // 3PL is back: stub answers 200 now
        assertEquals(2, threePl.requests.size)
        assertEquals(0, pendingMessages(reservation.id))
        assertEquals(1, threePl.requests.map { it.idempotencyKey }.toSet().size, "a retry reuses the same idempotency key")
    }

    @Test
    fun `after too many failures the message moves to the dead letter table`() {
        val (sku, warehouse) = givenStock(quantity = 5, external = true)
        val reservation = reservationService.reserve(sku, warehouse, quantity = 1)
        threePl.respondWith(503, 503, 503) // max-attempts is 3 in the test profile

        repeat(3) {
            makeDueNow()
            dispatcher.dispatchDue()
        }

        assertEquals(0, pendingMessages(reservation.id))
        assertEquals(3, deadLetterAttempts(reservation.id))
    }

    @Test
    fun `a message the 3PL rejects as invalid is dead-lettered without retrying`() {
        val (sku, warehouse) = givenStock(quantity = 5, external = true)
        val reservation = reservationService.reserve(sku, warehouse, quantity = 1)
        threePl.respondWith(422)

        dispatcher.dispatchDue()

        assertEquals(1, threePl.requests.size)
        assertEquals(1, deadLetterAttempts(reservation.id))
    }

    @Test
    fun `a cancel never overtakes the order it cancels`() {
        val (sku, warehouse) = givenStock(quantity = 5, external = true)
        val reservation = reservationService.reserve(sku, warehouse, quantity = 1)
        threePl.respondWith(503) // ORDER_PLACED fails and waits for its retry...
        dispatcher.dispatchDue()
        reservationService.cancel(reservation.id) // ...meanwhile the customer cancels

        dispatcher.dispatchDue()
        assertEquals(listOf("/orders"), threePl.requests.map { it.path }, "cancel must wait for the order")

        makeDueNow()
        dispatcher.dispatchDue()
        assertEquals(listOf("/orders", "/orders", "/orders/${reservation.id}/cancel"), threePl.requests.map { it.path })
    }

    private fun pendingMessages(reservationId: UUID): Int =
        jdbc.queryForObject("select count(*) from outbox_messages where aggregate_id = ?", Int::class.java, reservationId)!!

    private fun attemptsOf(reservationId: UUID): Int =
        jdbc.queryForObject("select attempts from outbox_messages where aggregate_id = ?", Int::class.java, reservationId)!!

    private fun secondsUntilNextAttempt(reservationId: UUID): Double = jdbc.queryForObject(
        "select extract(epoch from next_attempt_at - now()) from outbox_messages where aggregate_id = ?",
        Double::class.java, reservationId,
    )!!

    private fun deadLetterAttempts(reservationId: UUID): Int = jdbc.queryForObject(
        "select attempts from dead_letters where source = 'OUTBOX' and aggregate_id = ?", Int::class.java, reservationId,
    )!!

    /** Instead of really waiting for the backoff, we move the retry time to "now". */
    private fun makeDueNow() {
        jdbc.update("update outbox_messages set next_attempt_at = now() - interval '1 second'")
    }
}
