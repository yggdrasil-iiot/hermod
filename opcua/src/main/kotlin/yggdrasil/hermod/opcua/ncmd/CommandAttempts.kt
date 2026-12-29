package yggdrasil.hermod.opcua.ncmd

import yggdrasil.hermod.opcua.OpcuaDb
import java.sql.Connection
import java.sql.ResultSet

/**
 * Command attempts and unconfirmed results (R02, `docs/contracts/r02-command-tracking.md`).
 *
 * An attempt is keyed by `(executionInstanceId, stepId, businessRequestId, attemptNo)` (C1) and carries a fresh
 * `cmdId` that is never reused. The row is stored in state [AttemptState.SENDING] before the NCMD is published,
 * so a restart while waiting leaves evidence that the command may have reached the device.
 */
data class AttemptKey(val executionInstanceId: String, val stepId: String, val businessRequestId: String)

enum class AttemptState { SENDING, APPLIED, REFUSED, UNCONFIRMED }

data class Attempt(
    val key: AttemptKey,
    val attemptNo: Int,
    val cmdId: String,
    val op: String,
    val target: String,
    val value: String?,
    /** value read from the target before the first attempt of this request; kept so a held step that runs again
     *  does not read its own write back as the prior value. `hasPrior=false` means no read was made. */
    val hasPrior: Boolean,
    val prior: String?,
    val state: AttemptState,
    val detail: String,
    val createdAtMs: Long,
    val answeredAtMs: Long? = null,
)

/** C7: an operator's resolution of an [AttemptState.UNCONFIRMED] attempt. */
data class Resolution(
    val cmdId: String,
    val resolvedBy: String,
    val resolvedAtMs: Long,
    val outcome: ResolutionOutcome,
    val evidence: String,
    val note: String,
)

enum class ResolutionOutcome { APPLIED, NOT_APPLIED }

/** C6: a response that arrived after its wait ended. */
data class LateResponse(val cmdId: String, val ok: Boolean, val detail: String, val arrivedAtMs: Long, val afterResolution: Boolean)

interface CommandAttemptStore {
    /** The attempt with the highest attemptNo for [key], or null. */
    fun latest(key: AttemptKey): Attempt?
    /** The first attempt for [key] (holds the prior value), or null. */
    fun first(key: AttemptKey): Attempt?
    /** Inserts a new attempt; false when that (key, attemptNo) or cmdId already exists. */
    fun insert(a: Attempt): Boolean
    /** Moves a SENDING attempt to [state]; false when it is no longer SENDING. */
    fun settle(cmdId: String, state: AttemptState, detail: String, atMs: Long): Boolean
    fun byCmdId(cmdId: String): Attempt?
    fun resolution(cmdId: String): Resolution?
    /** Stores [r] when its attempt is UNCONFIRMED and has no resolution yet; false otherwise. */
    fun resolve(r: Resolution): Boolean
    /** Stores [r] once: every worker hears the same response, and each of them records it. */
    fun recordLate(r: LateResponse)
    fun lateResponses(cmdId: String): List<LateResponse>
    /** UNCONFIRMED attempts that have no resolution, oldest first. */
    fun openUnconfirmed(): List<Attempt>
}

/** Postgres store. The tables are created on first use (idempotent DDL), so no separate migration step. */
class JdbcCommandAttemptStore(private val connect: () -> Connection = OpcuaDb::connect) : CommandAttemptStore {

    @Volatile private var ready = false

    private fun <T> db(block: (Connection) -> T): T = connect().use { c ->
        // IF NOT EXISTS does not keep two workers that create the same table at once apart; the lock does.
        if (!ready) { locked(c, "hermod-ddl") { c.createStatement().use { it.execute(DDL) } }; ready = true }
        block(c)
    }

    /** [work] in one transaction, with nobody else inside the same [name]. */
    private fun <T> locked(c: Connection, name: String, work: () -> T): T {
        c.autoCommit = false
        try {
            c.prepareStatement("SELECT pg_advisory_xact_lock(hashtext(?))").use { it.setString(1, name); it.execute() }
            return work().also { c.commit() }
        } catch (e: Exception) { c.rollback(); throw e } finally { c.autoCommit = true }
    }

    override fun latest(key: AttemptKey): Attempt? = one("$SELECT WHERE execution_instance_id=? AND step_id=? AND business_request_id=? ORDER BY attempt_no DESC LIMIT 1", key)
    override fun first(key: AttemptKey): Attempt? = one("$SELECT WHERE execution_instance_id=? AND step_id=? AND business_request_id=? ORDER BY attempt_no ASC LIMIT 1", key)

    private fun one(sql: String, key: AttemptKey): Attempt? = db { c ->
        c.prepareStatement(sql).use { ps ->
            ps.setString(1, key.executionInstanceId); ps.setString(2, key.stepId); ps.setString(3, key.businessRequestId)
            ps.executeQuery().use { rs -> if (rs.next()) row(rs) else null }
        }
    }

    override fun insert(a: Attempt): Boolean = db { c ->
        c.prepareStatement(
            "INSERT INTO command_attempt(execution_instance_id, step_id, business_request_id, attempt_no, cmd_id, op, target, value, " +
                "has_prior, prior, state, detail, created_at_ms) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING"
        ).use { ps ->
            ps.setString(1, a.key.executionInstanceId); ps.setString(2, a.key.stepId); ps.setString(3, a.key.businessRequestId)
            ps.setInt(4, a.attemptNo); ps.setString(5, a.cmdId); ps.setString(6, a.op); ps.setString(7, a.target)
            ps.setString(8, a.value); ps.setBoolean(9, a.hasPrior); ps.setString(10, a.prior); ps.setString(11, a.state.name)
            ps.setString(12, a.detail); ps.setLong(13, a.createdAtMs)
            ps.executeUpdate() == 1
        }
    }

    override fun settle(cmdId: String, state: AttemptState, detail: String, atMs: Long): Boolean = db { c ->
        c.prepareStatement("UPDATE command_attempt SET state=?, detail=?, answered_at_ms=? WHERE cmd_id=? AND state='SENDING'").use { ps ->
            ps.setString(1, state.name); ps.setString(2, detail); ps.setLong(3, atMs); ps.setString(4, cmdId)
            ps.executeUpdate() == 1
        }
    }

    override fun byCmdId(cmdId: String): Attempt? = db { c ->
        c.prepareStatement("$SELECT WHERE cmd_id=?").use { ps ->
            ps.setString(1, cmdId); ps.executeQuery().use { rs -> if (rs.next()) row(rs) else null }
        }
    }

    override fun resolution(cmdId: String): Resolution? = db { c ->
        c.prepareStatement("SELECT cmd_id, resolved_by, resolved_at_ms, outcome, evidence, note FROM command_resolution WHERE cmd_id=?").use { ps ->
            ps.setString(1, cmdId)
            ps.executeQuery().use { rs ->
                if (!rs.next()) null else Resolution(rs.getString(1), rs.getString(2), rs.getLong(3),
                    ResolutionOutcome.valueOf(rs.getString(4)), rs.getString(5), rs.getString(6))
            }
        }
    }

    override fun resolve(r: Resolution): Boolean = db { c ->
        // The insert happens only while the attempt is UNCONFIRMED; the primary key refuses a second resolution.
        c.prepareStatement(
            "INSERT INTO command_resolution(cmd_id, resolved_by, resolved_at_ms, outcome, evidence, note) " +
                "SELECT ?,?,?,?,?,? WHERE EXISTS (SELECT 1 FROM command_attempt WHERE cmd_id=? AND state='UNCONFIRMED') " +
                "ON CONFLICT DO NOTHING"
        ).use { ps ->
            ps.setString(1, r.cmdId); ps.setString(2, r.resolvedBy); ps.setLong(3, r.resolvedAtMs); ps.setString(4, r.outcome.name)
            ps.setString(5, r.evidence); ps.setString(6, r.note); ps.setString(7, r.cmdId)
            ps.executeUpdate() == 1
        }
    }

    override fun recordLate(r: LateResponse) = db { c ->
        locked(c, "hermod-late:${r.cmdId}") {
            c.prepareStatement(
                "INSERT INTO command_late_response(cmd_id, ok, detail, arrived_at_ms, after_resolution) SELECT ?,?,?,?,? WHERE NOT EXISTS " +
                    "(SELECT 1 FROM command_late_response WHERE cmd_id=? AND ok=? AND detail=? AND after_resolution=?)"
            ).use { ps ->
                ps.setString(1, r.cmdId); ps.setBoolean(2, r.ok); ps.setString(3, r.detail); ps.setLong(4, r.arrivedAtMs); ps.setBoolean(5, r.afterResolution)
                ps.setString(6, r.cmdId); ps.setBoolean(7, r.ok); ps.setString(8, r.detail); ps.setBoolean(9, r.afterResolution)
                ps.executeUpdate(); Unit
            }
        }
    }

    override fun lateResponses(cmdId: String): List<LateResponse> = db { c ->
        c.prepareStatement("SELECT cmd_id, ok, detail, arrived_at_ms, after_resolution FROM command_late_response WHERE cmd_id=? ORDER BY arrived_at_ms, id").use { ps ->
            ps.setString(1, cmdId)
            ps.executeQuery().use { rs ->
                buildList { while (rs.next()) add(LateResponse(rs.getString(1), rs.getBoolean(2), rs.getString(3), rs.getLong(4), rs.getBoolean(5))) }
            }
        }
    }

    override fun openUnconfirmed(): List<Attempt> = db { c ->
        c.prepareStatement("$SELECT a WHERE a.state='UNCONFIRMED' AND NOT EXISTS (SELECT 1 FROM command_resolution r WHERE r.cmd_id=a.cmd_id) ORDER BY a.created_at_ms")
            .use { ps -> ps.executeQuery().use { rs -> buildList { while (rs.next()) add(row(rs)) } } }
    }

    private fun row(rs: ResultSet) = Attempt(
        AttemptKey(rs.getString("execution_instance_id"), rs.getString("step_id"), rs.getString("business_request_id")),
        rs.getInt("attempt_no"), rs.getString("cmd_id"), rs.getString("op"), rs.getString("target"), rs.getString("value"),
        rs.getBoolean("has_prior"), rs.getString("prior"), AttemptState.valueOf(rs.getString("state")), rs.getString("detail"),
        rs.getLong("created_at_ms"), rs.getLong("answered_at_ms").takeUnless { rs.wasNull() },
    )

    companion object {
        private const val SELECT = "SELECT * FROM command_attempt"
        val DDL = """
            CREATE TABLE IF NOT EXISTS command_attempt (
              execution_instance_id text   NOT NULL,
              step_id               text   NOT NULL,
              business_request_id   text   NOT NULL,
              attempt_no            int    NOT NULL,
              cmd_id                text   NOT NULL UNIQUE,
              op                    text   NOT NULL,
              target                text   NOT NULL,
              value                 text,
              has_prior             boolean NOT NULL DEFAULT false,
              prior                 text,
              state                 text   NOT NULL,
              detail                text   NOT NULL DEFAULT '',
              created_at_ms         bigint NOT NULL,
              answered_at_ms        bigint,
              PRIMARY KEY (execution_instance_id, step_id, business_request_id, attempt_no)
            );
            CREATE TABLE IF NOT EXISTS command_resolution (
              cmd_id         text   PRIMARY KEY,
              resolved_by    text   NOT NULL,
              resolved_at_ms bigint NOT NULL,
              outcome        text   NOT NULL,
              evidence       text   NOT NULL,
              note           text   NOT NULL DEFAULT ''
            );
            CREATE TABLE IF NOT EXISTS command_late_response (
              id               bigserial PRIMARY KEY,
              cmd_id           text    NOT NULL,
              ok               boolean NOT NULL,
              detail           text    NOT NULL DEFAULT '',
              arrived_at_ms    bigint  NOT NULL,
              after_resolution boolean NOT NULL
            );
        """.trimIndent()
    }
}

/** In-memory store for tests and for runs with no database. Same decisions as [JdbcCommandAttemptStore]. */
class InMemoryCommandAttemptStore : CommandAttemptStore {
    private val attempts = mutableListOf<Attempt>()
    private val resolutions = mutableMapOf<String, Resolution>()
    private val late = mutableListOf<LateResponse>()

    @Synchronized override fun latest(key: AttemptKey) = attempts.filter { it.key == key }.maxByOrNull { it.attemptNo }
    @Synchronized override fun first(key: AttemptKey) = attempts.filter { it.key == key }.minByOrNull { it.attemptNo }
    @Synchronized override fun insert(a: Attempt): Boolean {
        if (attempts.any { (it.key == a.key && it.attemptNo == a.attemptNo) || it.cmdId == a.cmdId }) return false
        attempts += a; return true
    }
    @Synchronized override fun settle(cmdId: String, state: AttemptState, detail: String, atMs: Long): Boolean {
        val i = attempts.indexOfFirst { it.cmdId == cmdId && it.state == AttemptState.SENDING }
        if (i < 0) return false
        attempts[i] = attempts[i].copy(state = state, detail = detail, answeredAtMs = atMs); return true
    }
    @Synchronized override fun byCmdId(cmdId: String) = attempts.firstOrNull { it.cmdId == cmdId }
    @Synchronized override fun resolution(cmdId: String) = resolutions[cmdId]
    @Synchronized override fun resolve(r: Resolution): Boolean {
        if (byCmdId(r.cmdId)?.state != AttemptState.UNCONFIRMED || r.cmdId in resolutions) return false
        resolutions[r.cmdId] = r; return true
    }
    @Synchronized override fun recordLate(r: LateResponse) { if (late.none { it.copy(arrivedAtMs = r.arrivedAtMs) == r }) late += r }
    @Synchronized override fun lateResponses(cmdId: String) = late.filter { it.cmdId == cmdId }
    @Synchronized override fun openUnconfirmed() =
        attempts.filter { it.state == AttemptState.UNCONFIRMED && it.cmdId !in resolutions }.sortedBy { it.createdAtMs }
    @Synchronized fun all(): List<Attempt> = attempts.toList()
}
