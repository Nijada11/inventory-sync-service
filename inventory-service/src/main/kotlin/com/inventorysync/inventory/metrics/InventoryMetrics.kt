package com.inventorysync.inventory.metrics

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import java.util.concurrent.atomic.AtomicLong

/**
 * All business metrics in one place. Micrometer is a facade (like SLF4J for logging): we record
 * metrics here, and the Prometheus registry exposes them at /actuator/prometheus, e.g.
 *
 *   inventory_webhook_events_total{outcome="duplicate"} 8.0
 *
 * Two kinds of meters:
 *  - Counter: only goes up (events processed). Prometheus computes rates from it: increase(x[5m]).
 *  - Gauge:   a current value that can go up and down (queue length, differences in the last run).
 *
 * Every counter is registered at 0 on startup. A counter that only appears when it first becomes 1
 * makes increase() miss that first event, and dashboards show "No data" instead of 0.
 */
@Component
class InventoryMetrics(private val registry: MeterRegistry, private val jdbc: JdbcTemplate) {

    private val webhookOutcomes = listOf("applied", "duplicate", "stale", "dead_lettered")
    private val reservationOutcomes = listOf("reserved", "insufficient_stock", "conflict")
    private val deliveryResults = listOf("delivered", "retry", "dead_lettered")
    private val failureTypes = listOf("outbox_delivery", "webhook_dead_lettered")

    private val lastReconciliationDifferences = AtomicLong(0)
    private val lastReconciliationSuccess = AtomicLong(0)

    init {
        webhookOutcomes.forEach { webhookCounter(it) }
        reservationOutcomes.forEach { reservationCounter(it) }
        deliveryResults.forEach { deliveryCounter(it) }
        failureTypes.forEach { failedCounter(it) }
        listOf("succeeded", "failed").forEach { reconciliationRunCounter(it) }
        differencesFoundCounter()

        Gauge.builder("inventory.reconciliation.differences", lastReconciliationDifferences) { it.get().toDouble() }
            .description("Stock differences found by the most recent successful reconciliation")
            .register(registry)
        Gauge.builder("inventory.reconciliation.last.success.timestamp", lastReconciliationSuccess) { it.get().toDouble() }
            .description("Unix time of the last successful reconciliation (0 = never)")
            .baseUnit("seconds")
            .register(registry)

        // Gauges backed by a database query. They are evaluated on every Prometheus scrape (every few
        // seconds), so the queries must be cheap: both use the outbox indexes / small tables.
        Gauge.builder("inventory.outbox.pending") { query("select count(*) from outbox_messages") }
            .description("Messages waiting to be sent to the 3PL")
            .register(registry)
        Gauge.builder("inventory.outbox.oldest.age") {
            query("select coalesce(extract(epoch from now() - min(created_at)), 0) from outbox_messages")
        }
            .description("Age of the oldest message waiting to be sent to the 3PL")
            .baseUnit("seconds")
            .register(registry)
        listOf("OUTBOX", "WEBHOOK_3PL").forEach { source ->
            Gauge.builder("inventory.dead.letters") { query("select count(*) from dead_letters where source = '$source'") }
                .description("Messages in the dead letter table, waiting for a human")
                .tag("source", source.lowercase())
                .register(registry)
        }
    }

    fun webhookEvent(outcome: String) {
        webhookCounter(outcome).increment()
        if (outcome == "dead_lettered") failedCounter("webhook_dead_lettered").increment()
    }

    fun reservation(outcome: String) = reservationCounter(outcome).increment()

    fun outboxDelivery(result: String) {
        deliveryCounter(result).increment()
        if (result != "delivered") failedCounter("outbox_delivery").increment()
    }

    fun reconciliationSucceeded(differences: Int, finishedAtEpochSeconds: Long) {
        reconciliationRunCounter("succeeded").increment()
        differencesFoundCounter().increment(differences.toDouble())
        lastReconciliationDifferences.set(differences.toLong())
        lastReconciliationSuccess.set(finishedAtEpochSeconds)
    }

    fun reconciliationFailed() = reconciliationRunCounter("failed").increment()

    // Micrometer returns the existing counter when name + tags match, so these are cheap lookups.
    private fun webhookCounter(outcome: String) = Counter.builder("inventory.webhook.events")
        .description("Stock events received from the 3PL, by outcome").tag("outcome", outcome).register(registry)

    private fun reservationCounter(outcome: String) = Counter.builder("inventory.reservations")
        .description("Reservation attempts, by outcome").tag("outcome", outcome).register(registry)

    private fun deliveryCounter(result: String) = Counter.builder("inventory.outbox.deliveries")
        .description("Attempts to deliver outbox messages to the 3PL, by result").tag("result", result).register(registry)

    private fun failedCounter(type: String) = Counter.builder("inventory.failed.events")
        .description("Events that failed: an outbox delivery attempt that failed, or a webhook we could not process")
        .tag("type", type).register(registry)

    private fun reconciliationRunCounter(status: String) = Counter.builder("inventory.reconciliation.runs")
        .description("Reconciliation runs, by status").tag("status", status).register(registry)

    private fun differencesFoundCounter() = Counter.builder("inventory.reconciliation.differences.found")
        .description("Total stock differences found over all reconciliation runs").register(registry)

    private fun query(sql: String): Double =
        try {
            jdbc.queryForObject(sql, Double::class.java) ?: 0.0
        } catch (e: Exception) {
            Double.NaN // database unreachable: report "unknown", not a misleading 0
        }
}
