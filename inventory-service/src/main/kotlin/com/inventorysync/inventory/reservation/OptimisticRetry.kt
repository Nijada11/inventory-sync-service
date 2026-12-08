package com.inventorysync.inventory.reservation

import com.inventorysync.inventory.common.ConcurrentUpdateException
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.stereotype.Component
import java.util.concurrent.ThreadLocalRandom

@ConfigurationProperties("inventory.reservations")
data class ReservationProperties(
    val maxAttempts: Int = 5,
    val baseBackoffMs: Long = 10,
)

/**
 * Optimistic locking only *detects* a conflict; it does not resolve it. A conflict means
 * "somebody changed this stock row after you read it", not "there is no stock left".
 * So we simply try again with fresh data. On the retry the business rule decides:
 * either there is still stock (success) or there isn't (InsufficientStockException).
 *
 * Each attempt must be a NEW transaction: after a failed commit the old persistence context
 * holds stale data, so retrying inside the same transaction would fail again forever.
 */
@Component
class OptimisticRetry(private val properties: ReservationProperties) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun <T> run(operation: String, block: () -> T): T {
        var attempt = 1
        while (true) {
            try {
                return block()
            } catch (e: OptimisticLockingFailureException) {
                if (attempt >= properties.maxAttempts) {
                    log.warn("{} gave up after {} attempts due to concurrent updates", operation, attempt)
                    throw ConcurrentUpdateException("$operation failed after $attempt attempts due to concurrent updates; please retry")
                }
                // Exponential backoff with jitter: waiting a random time spreads the competing
                // requests out so they don't all collide again at the same moment.
                val maxSleep = properties.baseBackoffMs shl (attempt - 1)
                Thread.sleep(ThreadLocalRandom.current().nextLong(1, maxSleep + 1))
                attempt++
            }
        }
    }
}
