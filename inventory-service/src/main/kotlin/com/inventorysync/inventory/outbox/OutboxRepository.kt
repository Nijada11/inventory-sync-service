package com.inventorysync.inventory.outbox

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import tools.jackson.databind.ObjectMapper
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.util.UUID

enum class OutboxMessageType { ORDER_PLACED, ORDER_CANCELLED }

data class OutboxMessage(
    val id: Long,
    val type: OutboxMessageType,
    val aggregateId: UUID,
    val payloadJson: String,
    val attempts: Int,
)

@Repository
class OutboxRepository(
    private val jdbc: JdbcTemplate,
    private val objectMapper: ObjectMapper,
    private val clock: Clock,
) {
    /** Must be called inside the business transaction: that is the whole point of the outbox. */
    fun enqueue(type: OutboxMessageType, aggregateId: UUID, payload: Map<String, Any>) {
        val now = Timestamp.from(Instant.now(clock))
        jdbc.update(
            """
            insert into outbox_messages (message_type, aggregate_id, payload, next_attempt_at, created_at)
            values (?, ?, ?::jsonb, ?, ?)
            """.trimIndent(),
            type.name, aggregateId, objectMapper.writeValueAsString(payload), now, now,
        )
    }

    /**
     * Picks the next message that is due and LOCKS it for the current transaction.
     *
     *  - "for update skip locked": if several dispatcher instances run (e.g. 3 pods), each one
     *    grabs a different message instead of waiting for, or double-sending, the same one.
     *  - "not exists (... e.id < o.id)": messages about the same reservation are sent in order.
     *    A CANCEL must never overtake the PLACE it refers to, even while PLACE is waiting for a retry.
     */
    fun lockNextDue(): OutboxMessage? = jdbc.query(
        """
        select o.id, o.message_type, o.aggregate_id, o.payload::text as payload, o.attempts
        from outbox_messages o
        where o.next_attempt_at <= ?
          and not exists (select 1 from outbox_messages e where e.aggregate_id = o.aggregate_id and e.id < o.id)
        order by o.id
        limit 1
        for update skip locked
        """.trimIndent(),
        { rs, _ ->
            OutboxMessage(
                id = rs.getLong("id"),
                type = OutboxMessageType.valueOf(rs.getString("message_type")),
                aggregateId = rs.getObject("aggregate_id", UUID::class.java),
                payloadJson = rs.getString("payload"),
                attempts = rs.getInt("attempts"),
            )
        },
        Timestamp.from(Instant.now(clock)),
    ).firstOrNull()

    fun delete(id: Long) {
        jdbc.update("delete from outbox_messages where id = ?", id)
    }

    fun scheduleRetry(id: Long, attempts: Int, nextAttemptAt: Instant, error: String) {
        jdbc.update(
            "update outbox_messages set attempts = ?, next_attempt_at = ?, last_error = ? where id = ?",
            attempts, Timestamp.from(nextAttemptAt), error.take(2000), id,
        )
    }
}
