package yggdrasil.hermod.registry

import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID

/**
 * R01 governance event ledger (docs/contracts/r01-execution-instance.md, D6 and D8).
 *
 * One row per event, keyed by a UUID [Stored.eventId] issued when the event is first stored. Each execution instance
 * has at most one `RECONCILING` row and at most one terminal row (`CONFIRMED` or `RECON_FAILED`), held by a unique
 * constraint on `(execution_instance_id, terminal)`. [Stored.position] is a gapless counter per scope (the stream id,
 * or `-` when no stream is configured), assigned in the same transaction as the row with the counter row locked:
 * a rollback leaves no gap, and a later position is never committed before an earlier one, so a reader that saw
 * position N never finds a new event below N afterwards.
 *
 * A stored event is committed whether or not it was sent. [markPublished] records the hand-off to a connected MQTT
 * client, and [unpublished] lists what the sweep still has to send. Rows of the older `emitted_event` table are kept
 * as history and are never sent again (D9).
 *
 * An execution seen terminal gets an `event_pending` row in the transaction that sets its final status
 * ([RunStore.markTerminal]); storing its terminal event deletes that row in the event's own transaction (H2 item 7).
 * [creationPending] lists the executions whose terminal event is still to be decided; [unpublished] the stored events
 * still to be sent. [backlog] counts the two apart.
 */
open class GovernanceEventLedger(private val connect: () -> Connection) {

    /** The execution an event belongs to. [streamId] null means no stream is configured (scope `-`). */
    data class Slot(val executionInstanceId: String, val streamId: String?, val runId: String, val runGeneration: Long?) {
        val scope: String get() = streamId ?: NO_STREAM
    }

    /** An execution seen terminal whose terminal event is not stored yet. */
    data class Pending(
        val slot: Slot,
        val finalStatus: String,
        val engine: String,
        val workflow: String,
        val attempts: Int = 0,
        val lastError: String? = null,
    )

    /** The terminal events of a scope up to [position], read in one snapshot with [position] itself (H3 snapshot). */
    data class Snapshot(val position: Long, val terminals: List<Stored>)

    /** Executions whose terminal event is still to be created, and stored events still to be sent. */
    data class Backlog(val creation: Int, val publish: Int)

    data class Stored(
        val eventId: String,
        val scope: String,
        val position: Long,
        val executionInstanceId: String,
        val runId: String,
        val runGeneration: Long?,
        val eventType: String,
        val eventSequence: Int,
        val occurredAt: Long,
        val eventJson: String,
        val publishedAt: Long?,
    )

    /**
     * Stores one event for [slot]. [render] receives the issued event id and position and returns the event body to
     * keep. Returns null, and stores nothing, when the instance already has an event of the same kind (a second
     * `RECONCILING`, or any second terminal event).
     */
    open fun append(slot: Slot, eventType: String, occurredAt: Long, render: (eventId: String, position: Long) -> String): Stored? {
        val terminal = isTerminal(eventType)
        return connect().use { c ->
            c.autoCommit = false
            try {
                c.prepareStatement("INSERT INTO event_counter(scope) VALUES (?) ON CONFLICT (scope) DO NOTHING")
                    .use { it.setString(1, slot.scope); it.executeUpdate() }
                // Locks the counter row until commit: concurrent appends in one scope are decided one after the other.
                val position = c.prepareStatement(
                    "UPDATE event_counter SET last_position = last_position + 1 WHERE scope=? RETURNING last_position"
                ).use { ps -> ps.setString(1, slot.scope); ps.executeQuery().use { rs -> rs.next(); rs.getLong(1) } }
                if (exists(c, slot.executionInstanceId, terminal)) {
                    c.rollback()
                    // decided earlier: nothing left to create (the counter update above is rolled back first)
                    if (terminal) { clearPending(c, slot.executionInstanceId); c.commit() }
                    return@use null
                }
                val eventId = UUID.randomUUID().toString()
                val sequence = if (terminal) 2 else 1
                val body = render(eventId, position)
                c.prepareStatement(
                    "INSERT INTO governance_event(event_id, scope, position, execution_instance_id, run_id, run_generation, " +
                        "event_type, terminal, event_sequence, occurred_at, schema_version, event_json) " +
                        "VALUES (?,?,?,?,?,?,?,?,?,?,?,?)"
                ).use { ps ->
                    ps.setString(1, eventId); ps.setString(2, slot.scope); ps.setLong(3, position)
                    ps.setString(4, slot.executionInstanceId); ps.setString(5, slot.runId)
                    if (slot.runGeneration == null) ps.setNull(6, java.sql.Types.BIGINT) else ps.setLong(6, slot.runGeneration)
                    ps.setString(7, eventType); ps.setBoolean(8, terminal); ps.setInt(9, sequence)
                    ps.setLong(10, occurredAt); ps.setInt(11, SCHEMA_VERSION); ps.setString(12, body)
                    ps.executeUpdate()
                }
                if (terminal) clearPending(c, slot.executionInstanceId)       // stored and released in one commit
                c.commit()
                Stored(eventId, slot.scope, position, slot.executionInstanceId, slot.runId, slot.runGeneration,
                    eventType, sequence, occurredAt, body, null)
            } catch (e: Exception) { c.rollback(); throw e } finally { c.autoCommit = true }
        }
    }

    /** True if the instance already has a terminal event ([terminal]) or a `RECONCILING` event (not [terminal]). */
    open fun has(executionInstanceId: String, terminal: Boolean): Boolean = connect().use { c -> exists(c, executionInstanceId, terminal) }

    /** Records that the event was handed to a connected MQTT client. */
    open fun markPublished(eventId: String, atMillis: Long): Unit = connect().use { c ->
        c.prepareStatement("UPDATE governance_event SET published_at=? WHERE event_id=? AND published_at IS NULL").use { ps ->
            ps.setLong(1, atMillis); ps.setString(2, eventId); ps.executeUpdate()
        }
    }

    /**
     * Stored events still to send, in position order. A `RECONCILING` whose instance already has a terminal event is
     * left out: sending it now would announce a state the execution has left.
     */
    open fun unpublished(limit: Int): List<Stored> = connect().use { c ->
        c.prepareStatement(
            "$SELECT e WHERE e.published_at IS NULL AND NOT (e.terminal = false AND EXISTS (SELECT 1 FROM governance_event t " +
                "WHERE t.execution_instance_id = e.execution_instance_id AND t.terminal)) ORDER BY e.scope, e.position LIMIT ?"
        ).use { ps -> ps.setInt(1, limit); ps.executeQuery().use { rs -> buildList { while (rs.next()) add(storedOf(rs)) } } }
    }

    /** Committed events of [scope] after [position], in position order. */
    open fun after(scope: String, position: Long, limit: Int): List<Stored> = connect().use { c ->
        c.prepareStatement("$SELECT e WHERE e.scope=? AND e.position > ? ORDER BY e.position LIMIT ?").use { ps ->
            ps.setString(1, scope); ps.setLong(2, position); ps.setInt(3, limit)
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(storedOf(rs)) } }
        }
    }

    /**
     * The highest committed position of [scope] and every terminal event at or below it, read in one repeatable-read
     * transaction: an event committed while this runs is either in the result or above [Snapshot.position], so a reader
     * that continues with [after] from that position misses nothing.
     */
    open fun terminalSnapshot(scope: String): Snapshot = connect().use { c ->
        val isolation = c.transactionIsolation
        c.autoCommit = false
        c.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
        try {
            val position = c.prepareStatement("SELECT coalesce(max(position), 0) FROM governance_event WHERE scope=?")
                .use { ps -> ps.setString(1, scope); ps.executeQuery().use { rs -> rs.next(); rs.getLong(1) } }
            val rows = c.prepareStatement("$SELECT e WHERE e.scope=? AND e.terminal AND e.position <= ? ORDER BY e.position")
                .use { ps ->
                    ps.setString(1, scope); ps.setLong(2, position)
                    ps.executeQuery().use { rs -> buildList { while (rs.next()) add(storedOf(rs)) } }
                }
            c.commit()
            Snapshot(position, rows)
        } catch (e: Exception) { c.rollback(); throw e } finally { c.autoCommit = true; c.transactionIsolation = isolation }
    }

    /** The events of one execution instance, in position order. */
    open fun forInstance(executionInstanceId: String): List<Stored> = connect().use { c ->
        c.prepareStatement("$SELECT e WHERE e.execution_instance_id=? ORDER BY e.position").use { ps ->
            ps.setString(1, executionInstanceId)
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(storedOf(rs)) } }
        }
    }

    /** Executions whose terminal event is still to be created, oldest first. */
    open fun creationPending(limit: Int): List<Pending> = connect().use { c ->
        c.prepareStatement(
            "SELECT execution_instance_id, stream_id, run_id, run_generation, final_status, engine, workflow, attempts, " +
                "last_error FROM event_pending ORDER BY created_at, execution_instance_id LIMIT ?"
        ).use { ps ->
            ps.setInt(1, limit)
            ps.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(Pending(
                        Slot(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4).takeUnless { rs.wasNull() }),
                        rs.getString(5), rs.getString(6), rs.getString(7), rs.getInt(8), rs.getString(9),
                    ))
                }
            }
        }
    }

    /** Records a failed attempt to create the terminal event of [executionInstanceId]; the row stays pending. */
    open fun creationFailed(executionInstanceId: String, error: String): Unit = connect().use { c ->
        c.prepareStatement("UPDATE event_pending SET attempts = attempts + 1, last_error = ? WHERE execution_instance_id = ?")
            .use { ps -> ps.setString(1, error.take(500)); ps.setString(2, executionInstanceId); ps.executeUpdate() }
    }

    /** Releases the pending row of an execution whose terminal event is already stored. */
    open fun releasePending(executionInstanceId: String): Unit = connect().use { c -> clearPending(c, executionInstanceId) }

    open fun backlog(): Backlog = connect().use { c ->
        c.createStatement().use { st ->
            st.executeQuery(
                "SELECT (SELECT count(*) FROM event_pending), (SELECT count(*) FROM governance_event e WHERE e.published_at IS NULL " +
                    "AND NOT (e.terminal = false AND EXISTS (SELECT 1 FROM governance_event t " +
                    "WHERE t.execution_instance_id = e.execution_instance_id AND t.terminal)))"
            ).use { rs -> rs.next(); Backlog(rs.getInt(1), rs.getInt(2)) }
        }
    }

    private fun clearPending(c: Connection, executionInstanceId: String) {
        c.prepareStatement("DELETE FROM event_pending WHERE execution_instance_id = ?")
            .use { it.setString(1, executionInstanceId); it.executeUpdate() }
    }

    private fun exists(c: Connection, executionInstanceId: String, terminal: Boolean): Boolean =
        c.prepareStatement("SELECT 1 FROM governance_event WHERE execution_instance_id=? AND terminal=?").use { ps ->
            ps.setString(1, executionInstanceId); ps.setBoolean(2, terminal); ps.executeQuery().use { it.next() }
        }

    private fun storedOf(rs: ResultSet) = Stored(
        eventId = rs.getString("event_id"),
        scope = rs.getString("scope"),
        position = rs.getLong("position"),
        executionInstanceId = rs.getString("execution_instance_id"),
        runId = rs.getString("run_id"),
        runGeneration = rs.getLong("run_generation").takeUnless { rs.wasNull() },
        eventType = rs.getString("event_type"),
        eventSequence = rs.getInt("event_sequence"),
        occurredAt = rs.getLong("occurred_at"),
        eventJson = rs.getString("event_json"),
        publishedAt = rs.getLong("published_at").takeUnless { rs.wasNull() },
    )

    companion object {
        /** The scope of events whose execution has no stream. */
        const val NO_STREAM = "-"
        /** The schemaVersion of events stored in this ledger. */
        const val SCHEMA_VERSION = 2

        fun isTerminal(eventType: String): Boolean = eventType != "RECONCILING"

        private const val SELECT = "SELECT e.event_id, e.scope, e.position, e.execution_instance_id, e.run_id, " +
            "e.run_generation, e.event_type, e.event_sequence, e.occurred_at, e.event_json, e.published_at FROM governance_event"
    }
}
