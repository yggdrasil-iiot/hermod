package yggdrasil.hermod.registry

import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID

/**
 * R01 execution instances and request ids (docs/contracts/r01-execution-instance.md, D1-D5).
 *
 * Every claim runs in one transaction under a per-scope advisory lock, so two requests with the same key, or two
 * starts in the same stream, are decided one after the other. An instance and its generation are stored before
 * the engine is asked to start or re-run (state PENDING_START); the caller moves it to ACTIVE once the engine
 * answered. [streamId] null means no stream is configured: instances are still issued, but get no generation and
 * the one-active-execution rule does not apply.
 */
open class ExecutionLedger(private val connect: () -> Connection, val streamId: String?) {

    enum class Origin { START, RERUN }
    enum class State { PENDING_START, ACTIVE, ENDED, REFUSED }

    data class Instance(
        val id: String,
        val runId: String?,
        val streamId: String?,
        val runGeneration: Long?,
        val origin: Origin,
        val previousInstanceId: String?,
        val state: State,
        val refusal: String?,
        val createdAtEpochMs: Long,
    )

    /** The request a key was first used for. */
    data class Request(val action: String, val target: String, val executionInstanceId: String)

    sealed interface Claim {
        /** New key; a new instance was issued (PENDING_START). */
        data class Issued(val instance: Instance) : Claim
        /** New key, linked to the instance it resumes; nothing new was issued. */
        data class Linked(val executionInstanceId: String) : Claim
        /** The key was used before; [instance] is null when it was linked to a legacy run with no instance row. */
        data class Repeat(val request: Request, val instance: Instance?) : Claim
        /** Another execution of the stream is not terminal yet (D3). */
        data class Busy(val active: Instance) : Claim
    }

    val scope: String get() = streamId ?: "-"

    /** Claims [key] for a start of [target]. [runId] is the engine id when the caller chooses it (Temporal). */
    open fun claimStart(key: String, action: String, target: String, runId: String?): Claim = tx { c ->
        repeat(c, key)?.let { return@tx it }
        active(c)?.let { return@tx Claim.Busy(it) }
        val inst = issue(c, runId, Origin.START, null)
        insertRequest(c, key, action, target, inst.id)
        Claim.Issued(inst)
    }

    /**
     * Claims [key] for a full re-run of [runId] (D4): [previousInstanceId] (the run's current instance, null for a
     * run started before R01) is ended and a new instance with the next generation is issued. The caller has
     * checked that the run is terminal in the engine.
     */
    open fun claimRerun(key: String, runId: String, previousInstanceId: String?): Claim = tx { c ->
        repeat(c, key)?.let { return@tx it }
        if (previousInstanceId != null) setState(c, previousInstanceId, State.ENDED, onlyFrom = setOf(State.PENDING_START, State.ACTIVE))
        active(c)?.let { return@tx Claim.Busy(it) }
        val inst = issue(c, runId, Origin.RERUN, previousInstanceId)
        insertRequest(c, key, "RETRY", runId, inst.id)
        Claim.Issued(inst)
    }

    /** Claims [key] for a resume of [runId] (D4): the key is linked to [currentInstanceId] and nothing is issued. */
    open fun claimResume(key: String, runId: String, currentInstanceId: String): Claim = tx { c ->
        repeat(c, key)?.let { return@tx it }
        insertRequest(c, key, "RETRY", runId, currentInstanceId)
        Claim.Linked(currentInstanceId)
    }

    /** The engine accepted the start or re-run: PENDING_START -> ACTIVE, recording the engine's run id. */
    open fun markStarted(id: String, runId: String): Unit = tx { c ->
        c.prepareStatement(
            "UPDATE execution_instance SET state='ACTIVE', run_id=? WHERE execution_instance_id=? AND state='PENDING_START'"
        ).use { it.setString(1, runId); it.setString(2, id); it.executeUpdate() }
    }

    /** A re-run was not sent: the instance is REFUSED with [reason] and stays in the ledger as evidence. */
    open fun refuse(id: String, reason: String): Unit = tx { c ->
        c.prepareStatement(
            "UPDATE execution_instance SET state='REFUSED', refusal=? WHERE execution_instance_id=? AND state='PENDING_START'"
        ).use { it.setString(1, reason); it.setString(2, id); it.executeUpdate() }
    }

    /**
     * The engine call failed before anything was started (the start threw): drop the claim so the same key can be
     * sent again. Only for a start whose instance is still PENDING_START.
     */
    open fun abandon(key: String, id: String): Unit = tx { c ->
        c.prepareStatement("DELETE FROM execution_request WHERE scope=? AND idempotency_key=? AND execution_instance_id=?")
            .use { it.setString(1, scope); it.setString(2, key); it.setString(3, id); it.executeUpdate() }
        c.prepareStatement("DELETE FROM execution_instance WHERE execution_instance_id=? AND state='PENDING_START'")
            .use { it.setString(1, id); it.executeUpdate() }
    }

    /** Drops a resume claim whose signal failed, so the same key can be sent again. */
    open fun releaseResume(key: String): Unit = tx { c ->
        c.prepareStatement("DELETE FROM execution_request WHERE scope=? AND idempotency_key=? AND action='RETRY'")
            .use { it.setString(1, scope); it.setString(2, key); it.executeUpdate() }
    }

    /** The instance's run is terminal in the engine. */
    open fun end(id: String): Unit = tx { c -> setState(c, id, State.ENDED, onlyFrom = setOf(State.PENDING_START, State.ACTIVE)) }

    /** Ends the ACTIVE instances of [runId] (called when the run is first seen terminal). */
    open fun endForRun(runId: String): Unit = tx { c ->
        c.prepareStatement("UPDATE execution_instance SET state='ENDED' WHERE run_id=? AND state='ACTIVE'")
            .use { it.setString(1, runId); it.executeUpdate() }
    }

    open fun get(id: String): Instance? = connect().use { c ->
        c.prepareStatement("$SELECT WHERE execution_instance_id=?").use { ps ->
            ps.setString(1, id); ps.executeQuery().use { rs -> if (rs.next()) instanceOf(rs) else null }
        }
    }

    /** The request [key] was first used for, or null. */
    open fun request(key: String): Request? = connect().use { c ->
        c.prepareStatement(
            "SELECT action, target, execution_instance_id FROM execution_request WHERE scope=? AND idempotency_key=?"
        ).use { ps ->
            ps.setString(1, scope); ps.setString(2, key)
            ps.executeQuery().use { rs -> if (rs.next()) Request(rs.getString(1), rs.getString(2), rs.getString(3)) else null }
        }
    }

    /** The non-terminal instance of the stream, or null (always null without a stream). */
    open fun activeInStream(): Instance? = connect().use { c -> active(c) }

    // ---- internals -------------------------------------------------------------------------------------------

    private fun <T> tx(block: (Connection) -> T): T = connect().use { c ->
        c.autoCommit = false
        try {
            c.prepareStatement("SELECT pg_advisory_xact_lock(hashtext(?))").use { it.setString(1, "hermod-execution:$scope"); it.execute() }
            val r = block(c)
            c.commit()
            r
        } catch (e: Exception) { c.rollback(); throw e } finally { c.autoCommit = true }
    }

    private fun repeat(c: Connection, key: String): Claim.Repeat? =
        c.prepareStatement(
            "SELECT action, target, execution_instance_id FROM execution_request WHERE scope=? AND idempotency_key=?"
        ).use { ps ->
            ps.setString(1, scope); ps.setString(2, key)
            ps.executeQuery().use { rs ->
                if (!rs.next()) null
                else {
                    val req = Request(rs.getString(1), rs.getString(2), rs.getString(3))
                    Claim.Repeat(req, instance(c, req.executionInstanceId))
                }
            }
        }

    private fun active(c: Connection): Instance? {
        val s = streamId ?: return null
        return c.prepareStatement("$SELECT WHERE stream_id=? AND state IN ('PENDING_START','ACTIVE')").use { ps ->
            ps.setString(1, s); ps.executeQuery().use { rs -> if (rs.next()) instanceOf(rs) else null }
        }
    }

    private fun issue(c: Connection, runId: String?, origin: Origin, previous: String?): Instance {
        val generation = streamId?.let { nextGeneration(c, it) }
        val id = UUID.randomUUID().toString()
        c.prepareStatement(
            "INSERT INTO execution_instance(execution_instance_id, run_id, stream_id, run_generation, origin, " +
                "previous_instance_id, state) VALUES (?,?,?,?,?,?,'PENDING_START')"
        ).use { ps ->
            ps.setString(1, id); ps.setString(2, runId); ps.setString(3, streamId)
            if (generation == null) ps.setNull(4, java.sql.Types.BIGINT) else ps.setLong(4, generation)
            ps.setString(5, origin.name); ps.setString(6, previous)
            ps.executeUpdate()
        }
        return instance(c, id)!!
    }

    // D3: the counter row is updated in the claim's transaction, so a rollback leaves no gap and no reuse.
    private fun nextGeneration(c: Connection, stream: String): Long {
        c.prepareStatement("INSERT INTO stream_counter(stream_id) VALUES (?) ON CONFLICT (stream_id) DO NOTHING")
            .use { it.setString(1, stream); it.executeUpdate() }
        return c.prepareStatement(
            "UPDATE stream_counter SET last_generation = last_generation + 1 WHERE stream_id=? RETURNING last_generation"
        ).use { ps -> ps.setString(1, stream); ps.executeQuery().use { rs -> rs.next(); rs.getLong(1) } }
    }

    private fun insertRequest(c: Connection, key: String, action: String, target: String, instanceId: String) {
        c.prepareStatement(
            "INSERT INTO execution_request(scope, idempotency_key, action, target, execution_instance_id) VALUES (?,?,?,?,?)"
        ).use { ps ->
            ps.setString(1, scope); ps.setString(2, key); ps.setString(3, action); ps.setString(4, target)
            ps.setString(5, instanceId); ps.executeUpdate()
        }
    }

    private fun setState(c: Connection, id: String, to: State, onlyFrom: Set<State>) {
        c.prepareStatement(
            "UPDATE execution_instance SET state=? WHERE execution_instance_id=? AND state = ANY(?)"
        ).use { ps ->
            ps.setString(1, to.name); ps.setString(2, id)
            ps.setArray(3, c.createArrayOf("text", onlyFrom.map { it.name }.toTypedArray()))
            ps.executeUpdate()
        }
    }

    private fun instance(c: Connection, id: String): Instance? =
        c.prepareStatement("$SELECT WHERE execution_instance_id=?").use { ps ->
            ps.setString(1, id); ps.executeQuery().use { rs -> if (rs.next()) instanceOf(rs) else null }
        }

    private fun instanceOf(rs: ResultSet) = Instance(
        id = rs.getString("execution_instance_id"),
        runId = rs.getString("run_id"),
        streamId = rs.getString("stream_id"),
        runGeneration = rs.getLong("run_generation").takeUnless { rs.wasNull() },
        origin = Origin.valueOf(rs.getString("origin")),
        previousInstanceId = rs.getString("previous_instance_id"),
        state = State.valueOf(rs.getString("state")),
        refusal = rs.getString("refusal"),
        createdAtEpochMs = rs.getTimestamp("created_at").time,
    )

    companion object {
        /** The instance id a resume links to when the run started before R01 and has no instance row. */
        fun legacyId(runId: String) = "legacy:$runId"

        private const val SELECT = "SELECT execution_instance_id, run_id, stream_id, run_generation, origin, " +
            "previous_instance_id, state, refusal, created_at FROM execution_instance"
    }
}
