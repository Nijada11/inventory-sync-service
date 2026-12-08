package com.inventorysync.inventory.deadletter

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.util.UUID

enum class DeadLetterSource { OUTBOX, WEBHOOK_3PL }

/**
 * The "dead letter" table: messages we could not process and stopped retrying.
 * Plain SQL (JdbcTemplate) is used for these technical tables: they are queues/logs, not domain
 * objects, and the SQL is easier to read than the equivalent JPA mapping.
 */
@Repository
class DeadLetterRepository(private val jdbc: JdbcTemplate, private val clock: Clock) {

    fun add(source: DeadLetterSource, messageType: String, aggregateId: UUID?, payloadJson: String, reason: String, attempts: Int) {
        jdbc.update(
            """
            insert into dead_letters (source, message_type, aggregate_id, payload, reason, attempts, created_at)
            values (?, ?, ?, ?::jsonb, ?, ?, ?)
            """.trimIndent(),
            source.name, messageType, aggregateId, payloadJson, reason.take(2000), attempts, Timestamp.from(Instant.now(clock)),
        )
    }
}
