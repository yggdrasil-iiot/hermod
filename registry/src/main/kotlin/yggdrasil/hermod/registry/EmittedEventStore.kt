package yggdrasil.hermod.registry

import java.sql.Connection

/** Write-once dedup ledger for the outbound governance-event surface (spec 2026-07-01).
 *  A claim records that an event was decided, not that it went out: [markPublished] records the
 *  hand-off to a connected MQTT client, and [unpublished] lists the claims the sweep must retry.
 *  `open` so the emitter's unit tests can substitute an in-memory claim set (no DB). */
open class EmittedEventStore(private val connect: () -> Connection) {

    /** A claimed event that was not handed to a connected client yet. */
    data class Pending(val runId: String, val eventType: String, val eventJson: String)

    /** true only when THIS call inserted the row (exactly-once under concurrency). [eventJson] is kept
     *  for redelivery; a claim without it is never retried. */
    open fun tryClaim(runId: String, eventType: String, atMillis: Long, eventJson: String? = null): Boolean =
        connect().use { c ->
            c.prepareStatement(
                "INSERT INTO emitted_event(run_id,event_type,emitted_at,event_json) VALUES(?,?,?,?) " +
                "ON CONFLICT (run_id,event_type) DO NOTHING"
            ).use { ps ->
                ps.setString(1, runId); ps.setString(2, eventType); ps.setLong(3, atMillis); ps.setString(4, eventJson)
                ps.executeUpdate() == 1
            }
        }

    /** Records that the claimed event was handed to a connected MQTT client. */
    open fun markPublished(runId: String, eventType: String, atMillis: Long): Unit =
        connect().use { c ->
            c.prepareStatement("UPDATE emitted_event SET published_at=? WHERE run_id=? AND event_type=?").use { ps ->
                ps.setLong(1, atMillis); ps.setString(2, runId); ps.setString(3, eventType); ps.executeUpdate()
            }
        }

    /** Claimed events still to send, oldest claim first. A RECONCILING whose run already has a terminal
     *  claim is left out: sending it now would announce a state the run has left. */
    open fun unpublished(limit: Int): List<Pending> =
        connect().use { c ->
            c.prepareStatement(
                "SELECT e.run_id, e.event_type, e.event_json FROM emitted_event e " +
                "WHERE e.published_at IS NULL AND e.event_json IS NOT NULL " +
                "AND NOT (e.event_type = 'RECONCILING' AND EXISTS (SELECT 1 FROM emitted_event t " +
                "WHERE t.run_id = e.run_id AND t.event_type IN ('CONFIRMED','RECON_FAILED'))) " +
                "ORDER BY e.emitted_at, e.run_id, e.event_type LIMIT ?"
            ).use { ps ->
                ps.setInt(1, limit)
                ps.executeQuery().use { rs ->
                    val out = mutableListOf<Pending>()
                    while (rs.next()) out += Pending(rs.getString(1), rs.getString(2), rs.getString(3))
                    out
                }
            }
        }

    /** True if (runId,eventType) was already claimed — used by the emitter's ordering guard. */
    open fun claimed(runId: String, eventType: String): Boolean =
        connect().use { c ->
            c.prepareStatement("SELECT 1 FROM emitted_event WHERE run_id=? AND event_type=?").use { ps ->
                ps.setString(1, runId); ps.setString(2, eventType)
                ps.executeQuery().use { it.next() }
            }
        }

    /** Test-support only (production clears the ledger inline in RunStore.clearArchive, Task 1.2). */
    fun clearForRun(runId: String): Unit =
        connect().use { c ->
            c.prepareStatement("DELETE FROM emitted_event WHERE run_id=?").use { ps ->
                ps.setString(1, runId); ps.executeUpdate()
            }
        }
}
