package com.inventorysync.inventory

import com.inventorysync.inventory.outbox.backoffFor
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals

/** A plain unit test: no Spring, no database, runs in milliseconds. */
class BackoffTest {
    private val base = Duration.ofSeconds(2)
    private val max = Duration.ofMinutes(5)

    @Test
    fun `the wait doubles after every failure`() {
        val waits = (1..5).map { backoffFor(it, base, max, jitter = 0.0).seconds }
        assertEquals(listOf(2L, 4L, 8L, 16L, 32L), waits)
    }

    @Test
    fun `the wait is capped`() {
        assertEquals(max, backoffFor(20, base, max, jitter = 0.0))
    }

    @Test
    fun `jitter adds at most 20 percent`() {
        assertEquals(Duration.ofMillis(2400), backoffFor(1, base, max, jitter = 0.2))
    }
}
