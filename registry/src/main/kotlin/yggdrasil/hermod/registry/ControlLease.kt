package yggdrasil.hermod.registry

import java.sql.Connection

/**
 * One row that says which control plane does the work only one of them may do. A holder keeps it by renewing it before it
 * runs out; when it stops, another takes the row once [ttlMs] has passed. The database's clock decides, so the clocks of
 * the control planes do not have to agree.
 *
 * [renew] answers the term: a number that goes up each time the row is taken, and never while it is kept. The table is
 * created on first use, like the one of the command attempts.
 */
open class ControlLease(private val name: String, private val holder: String, val ttlMs: Long, private val connect: () -> Connection) {

    @Volatile private var ready = false

    /** Takes or keeps the row. The term when [holder] has it now, null when somebody else does. */
    open fun renew(): Long? = connect().use { c ->
        if (!ready) { createOnce(c, DDL); ready = true }
        c.prepareStatement(
            "INSERT INTO control_lease AS l (name, holder, term, expires_at) VALUES (?, ?, 1, now() + make_interval(secs => ?)) " +
                "ON CONFLICT (name) DO UPDATE SET holder = EXCLUDED.holder, expires_at = EXCLUDED.expires_at, " +
                "term = l.term + CASE WHEN l.holder = EXCLUDED.holder AND l.expires_at > now() THEN 0 ELSE 1 END " +
                "WHERE l.holder = EXCLUDED.holder OR l.expires_at <= now() RETURNING term"
        ).use { ps ->
            ps.setString(1, name); ps.setString(2, holder); ps.setDouble(3, ttlMs / 1000.0)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
        }
    }

    /** Gives the row up, so that another does not have to wait for it to run out. The term stays. */
    open fun release(): Unit = connect().use { c ->
        c.prepareStatement("UPDATE control_lease SET expires_at = now() WHERE name = ? AND holder = ?").use { ps ->
            ps.setString(1, name); ps.setString(2, holder); ps.executeUpdate()
        }
    }

    companion object {
        private const val DDL = "CREATE TABLE IF NOT EXISTS control_lease (name text PRIMARY KEY, holder text NOT NULL, " +
            "term bigint NOT NULL, expires_at timestamptz NOT NULL)"

        /** `IF NOT EXISTS` does not keep two processes that create the same table at once apart; the lock does. */
        private fun createOnce(c: Connection, ddl: String) = c.createStatement().use {
            c.autoCommit = false
            try {
                it.execute("SELECT pg_advisory_xact_lock(hashtext('hermod-ddl'))")
                it.execute(ddl)
                c.commit()
            } catch (e: Exception) { c.rollback(); throw e } finally { c.autoCommit = true }
        }
    }
}
