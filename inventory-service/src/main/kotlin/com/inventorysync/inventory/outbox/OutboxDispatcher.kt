package com.inventorysync.inventory.outbox

import com.inventorysync.inventory.deadletter.DeadLetterRepository
import com.inventorysync.inventory.deadletter.DeadLetterSource
import com.inventorysync.inventory.metrics.InventoryMetrics
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ThreadLocalRandom

@ConfigurationProperties("inventory.outbox")
data class OutboxProperties(
    val dispatcherEnabled: Boolean = true,
    val pollIntervalMs: Long = 1000,
    val maxAttempts: Int = 10,
    val baseBackoff: Duration = Duration.ofSeconds(2),
    val maxBackoff: Duration = Duration.ofMinutes(5),
)

/**
 * Exponential backoff: each failure doubles the wait (2s, 4s, 8s, ...), capped at [maxBackoff].
 * A little random jitter (up to +20%) stops many messages from retrying at exactly the same moment
 * when the partner comes back online (the "thundering herd" problem).
 */
fun backoffFor(attempt: Int, base: Duration, max: Duration, jitter: Double = ThreadLocalRandom.current().nextDouble(0.0, 0.2)): Duration {
    val exponential = base.toMillis() * (1L shl (attempt - 1).coerceIn(0, 30))
    val capped = minOf(exponential, max.toMillis())
    return Duration.ofMillis((capped * (1 + jitter)).toLong())
}

@Component
class OutboxDispatcher(
    private val outbox: OutboxRepository,
    private val deadLetters: DeadLetterRepository,
    private val client: ThreePlClient,
    private val transactionTemplate: TransactionTemplate,
    private val properties: OutboxProperties,
    private val metrics: InventoryMetrics,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Sends up to [limit] due messages. Returns how many were handled (delivered, rescheduled or dead-lettered). */
    fun dispatchDue(limit: Int = 100): Int {
        var handled = 0
        while (handled < limit && dispatchOne()) handled++
        return handled
    }

    /**
     * One message per transaction: the row lock is held only while we talk to the partner about
     * that single message (bounded by the HTTP timeouts), and a failure affects only that message.
     */
    private fun dispatchOne(): Boolean = transactionTemplate.execute {
        val message = outbox.lockNextDue() ?: return@execute false
        val attempt = message.attempts + 1
        when (val result = client.send(message)) {
            DeliveryResult.Delivered -> {
                outbox.delete(message.id)
                metrics.outboxDelivery("delivered")
                log.info("Delivered {} for {} (attempt {})", message.type, message.aggregateId, attempt)
            }
            is DeliveryResult.RetryableFailure ->
                if (attempt >= properties.maxAttempts) {
                    moveToDeadLetters(message, attempt, "Gave up after $attempt attempts. Last error: ${result.reason}")
                } else {
                    val wait = backoffFor(attempt, properties.baseBackoff, properties.maxBackoff)
                    outbox.scheduleRetry(message.id, attempt, Instant.now(clock).plus(wait), result.reason)
                    metrics.outboxDelivery("retry")
                    log.warn("Delivery of {} for {} failed (attempt {}), retrying in {}: {}", message.type, message.aggregateId, attempt, wait, result.reason)
                }
            is DeliveryResult.PermanentFailure ->
                moveToDeadLetters(message, attempt, "Rejected by 3PL: ${result.reason}")
        }
        true
    }

    private fun moveToDeadLetters(message: OutboxMessage, attempts: Int, reason: String) {
        // Insert + delete in the same transaction: the message is moved, never lost or duplicated.
        deadLetters.add(DeadLetterSource.OUTBOX, message.type.name, message.aggregateId, message.payloadJson, reason, attempts)
        outbox.delete(message.id)
        metrics.outboxDelivery("dead_lettered")
        log.error("Moved {} for {} to dead letters: {}", message.type, message.aggregateId, reason)
    }
}

/** Runs the dispatcher periodically. Disabled in tests, which call dispatchDue() directly. */
@Component
@ConditionalOnProperty(prefix = "inventory.outbox", name = ["dispatcher-enabled"], havingValue = "true", matchIfMissing = true)
class OutboxScheduler(private val dispatcher: OutboxDispatcher) {
    @Scheduled(fixedDelayString = "\${inventory.outbox.poll-interval-ms:1000}")
    fun run() {
        dispatcher.dispatchDue()
    }
}
