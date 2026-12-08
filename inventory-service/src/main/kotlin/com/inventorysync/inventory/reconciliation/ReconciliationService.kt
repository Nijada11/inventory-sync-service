package com.inventorysync.inventory.reconciliation

import com.inventorysync.inventory.metrics.InventoryMetrics
import com.inventorysync.inventory.outbox.ThreePlClient
import com.inventorysync.inventory.outbox.ThreePlStockList
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.simple.SimpleJdbcInsert
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant

enum class DifferenceKind { QUANTITY_MISMATCH, MISSING_HERE, MISSING_AT_3PL }

data class StockDifference(
    val sku: String,
    val kind: DifferenceKind,
    val ourQuantity: Int?,
    val pendingAdjustment: Int,
    val theirQuantity: Int?,
    val difference: Int,
)

data class ReconciliationReport(
    val runId: Long,
    val warehouseCode: String,
    val status: String,
    val startedAt: Instant,
    val finishedAt: Instant?,
    val snapshotTakenAt: Instant?,
    val itemsChecked: Int,
    val itemsSkipped: Int,
    val differences: List<StockDifference>,
    val error: String?,
)

/** What we know about one SKU in the 3PL warehouse. */
private data class OurStock(val quantity: Int, val lastSyncedAt: Instant?)

/**
 * Compares our stock with the 3PL's full stock list and records every difference.
 *
 * It only REPORTS. When two systems disagree you don't yet know which one is wrong (a lost webhook?
 * a bug on our side? a miscount in the warehouse?), so overwriting automatically could hide the
 * real problem. The report + metric + alert bring a human in.
 */
@Service
class ReconciliationService(
    private val client: ThreePlClient,
    private val jdbc: JdbcTemplate,
    private val transactionTemplate: TransactionTemplate,
    private val metrics: InventoryMetrics,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun run(): ReconciliationReport {
        val startedAt = Instant.now(clock)
        val stockList = try {
            client.fetchStockList()
        } catch (e: Exception) {
            log.error("Reconciliation failed: could not fetch the 3PL stock list", e)
            metrics.reconciliationFailed()
            val runId = insertRun("unknown", startedAt, "FAILED", snapshotTakenAt = null, checked = 0, skipped = 0, differences = 0, error = e.message ?: e.javaClass.simpleName)
            return report(runId)
        }

        val (runId, differences) = transactionTemplate.execute { compareAndStore(stockList, startedAt) }
        metrics.reconciliationSucceeded(differences, Instant.now(clock).epochSecond)
        if (differences > 0) {
            log.warn("Reconciliation run {} found {} stock difference(s) in {}", runId, differences, stockList.warehouseCode)
        } else {
            log.info("Reconciliation run {}: {} matches the 3PL", runId, stockList.warehouseCode)
        }
        return report(runId)
    }

    private fun compareAndStore(stockList: ThreePlStockList, startedAt: Instant): Pair<Long, Int> {
        val ours = loadOurStock(stockList.warehouseCode)
        val pending = loadPendingAdjustments(stockList.warehouseCode)
        val theirs = stockList.items.associate { it.sku to it.quantity }

        var skipped = 0
        val differences = mutableListOf<StockDifference>()
        for (sku in (ours.keys + theirs.keys).sorted()) {
            val our = ours[sku]
            val their = theirs[sku]
            // We already applied a webhook that is NEWER than the 3PL's list for this SKU, so the list
            // is outdated for it. Comparing would report a false difference. Both timestamps come from
            // the 3PL's clock, so this comparison is fair.
            if (our?.lastSyncedAt != null && our.lastSyncedAt.isAfter(stockList.generatedAt)) {
                skipped++
                continue
            }
            // Units we reserved but the 3PL doesn't know about yet (still in our outbox) are expected
            // to make our number lower than theirs, so we add them back before comparing.
            val adjustment = pending[sku] ?: 0
            val expectedAtThem = (our?.quantity ?: 0) + adjustment
            val difference = (their ?: 0) - expectedAtThem
            val kind = when {
                our == null && their != null && their != adjustment -> DifferenceKind.MISSING_HERE
                their == null && expectedAtThem != 0 -> DifferenceKind.MISSING_AT_3PL
                their != null && our != null && difference != 0 -> DifferenceKind.QUANTITY_MISMATCH
                else -> null
            }
            if (kind != null) differences += StockDifference(sku, kind, our?.quantity, adjustment, their, difference)
        }

        val runId = insertRun(
            stockList.warehouseCode, startedAt, "SUCCEEDED", stockList.generatedAt,
            checked = (ours.keys + theirs.keys).size - skipped, skipped = skipped, differences = differences.size, error = null,
        )
        differences.forEach { d ->
            jdbc.update(
                """
                insert into reconciliation_differences (run_id, sku, kind, our_quantity, pending_adjustment, their_quantity, difference)
                values (?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
                runId, d.sku, d.kind.name, d.ourQuantity, d.pendingAdjustment, d.theirQuantity, d.difference,
            )
        }
        return runId to differences.size
    }

    private fun loadOurStock(warehouseCode: String): Map<String, OurStock> = jdbc.query(
        """
        select p.sku, s.quantity, s.last_synced_at
        from stock s
        join products p on p.id = s.product_id
        join warehouses w on w.id = s.warehouse_id
        where w.code = ?
        """.trimIndent(),
        { rs, _ -> rs.getString("sku") to OurStock(rs.getInt("quantity"), rs.getTimestamp("last_synced_at")?.toInstant()) },
        warehouseCode,
    ).toMap()

    /** +quantity for orders not yet delivered to the 3PL, -quantity for cancellations not yet delivered. */
    private fun loadPendingAdjustments(warehouseCode: String): Map<String, Int> = jdbc.query(
        """
        select p.sku,
               sum(case when o.message_type = 'ORDER_PLACED' then r.quantity else -r.quantity end) as adjustment
        from outbox_messages o
        join reservations r on r.id = o.aggregate_id
        join products p on p.id = r.product_id
        join warehouses w on w.id = r.warehouse_id
        where w.code = ?
        group by p.sku
        """.trimIndent(),
        { rs, _ -> rs.getString("sku") to rs.getInt("adjustment") },
        warehouseCode,
    ).toMap()

    private fun insertRun(
        warehouseCode: String, startedAt: Instant, status: String, snapshotTakenAt: Instant?,
        checked: Int, skipped: Int, differences: Int, error: String?,
    ): Long = SimpleJdbcInsert(jdbc).withTableName("reconciliation_runs").usingGeneratedKeyColumns("id")
        .executeAndReturnKey(
            mapOf(
                "warehouse_code" to warehouseCode,
                "started_at" to Timestamp.from(startedAt),
                "finished_at" to Timestamp.from(Instant.now(clock)),
                "status" to status,
                "snapshot_taken_at" to snapshotTakenAt?.let(Timestamp::from),
                "items_checked" to checked,
                "items_skipped" to skipped,
                "differences_found" to differences,
                "error" to error?.take(2000),
            ),
        ).toLong()

    fun latest(): ReconciliationReport? =
        jdbc.queryForList("select id from reconciliation_runs order by id desc limit 1", Long::class.java)
            .firstOrNull()?.let(::report)

    fun report(runId: Long): ReconciliationReport {
        val differences = jdbc.query(
            "select * from reconciliation_differences where run_id = ? order by sku",
            { rs, _ ->
                StockDifference(
                    sku = rs.getString("sku"),
                    kind = DifferenceKind.valueOf(rs.getString("kind")),
                    ourQuantity = rs.getObject("our_quantity") as Int?,
                    pendingAdjustment = rs.getInt("pending_adjustment"),
                    theirQuantity = rs.getObject("their_quantity") as Int?,
                    difference = rs.getInt("difference"),
                )
            },
            runId,
        )
        return jdbc.queryForObject(
            "select * from reconciliation_runs where id = ?",
            { rs, _ ->
                ReconciliationReport(
                    runId = rs.getLong("id"),
                    warehouseCode = rs.getString("warehouse_code"),
                    status = rs.getString("status"),
                    startedAt = rs.getTimestamp("started_at").toInstant(),
                    finishedAt = rs.getTimestamp("finished_at")?.toInstant(),
                    snapshotTakenAt = rs.getTimestamp("snapshot_taken_at")?.toInstant(),
                    itemsChecked = rs.getInt("items_checked"),
                    itemsSkipped = rs.getInt("items_skipped"),
                    differences = differences,
                    error = rs.getString("error"),
                )
            },
            runId,
        )!!
    }
}

/**
 * Runs the reconciliation every night. The cron expression is configurable; "-" disables it (tests).
 * With several instances of the service, each would run it: in production you'd add a distributed
 * lock (e.g. ShedLock on a database table) so exactly one instance runs the job.
 */
@Component
@ConditionalOnExpression("'\${inventory.reconciliation.cron:-}' != '-'")
class ReconciliationScheduler(private val reconciliationService: ReconciliationService) {
    @Scheduled(cron = "\${inventory.reconciliation.cron}", zone = "UTC")
    fun nightly() {
        reconciliationService.run()
    }
}
