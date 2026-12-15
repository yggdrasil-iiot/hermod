package yggdrasil.hermod.opcua

import java.sql.Connection

/**
 * Outcome tokens for the [command_audit] table. These exact names are the contract with the
 * Chunk-4 gate's SQL string queries — do NOT rename.
 */
/** Audit tokens. UNCONFIRMED (R02): the command was sent and no answer came; the step holds for a resolution. */
enum class AuditOutcome { WRITTEN, CONFIRMED, DENIED, EURANGE_REJECT, FAILED, RESTORED, UNCONFIRMED }

/**
 * Pure-JDBC persisted command audit writer. Each call opens+closes a single connection
 * (mirrors the comp_ledger pattern in `:app`). Writes one row per governed OPC-UA operation.
 */
object CommandAudit {
    fun record(
        runId: String,
        node: String,
        logicalNode: String,
        opcuaNode: String?,
        value: String?,
        allowed: Boolean,
        ruleId: String?,
        outcome: AuditOutcome,
        atMillis: Long = System.currentTimeMillis(),
        cmdId: String? = null,
    ) {
        OpcuaDb.connect().use { c ->
            if (!columnReady) {   // R02: older databases lack cmd_id; adding it here keeps the best-effort audit from failing
                c.createStatement().use { it.execute("ALTER TABLE command_audit ADD COLUMN IF NOT EXISTS cmd_id text") }
                columnReady = true
            }
            insert(c, runId, node, logicalNode, opcuaNode, value, allowed, ruleId, outcome, atMillis, cmdId)
        }
    }

    @Volatile private var columnReady = false

    private fun insert(
        c: Connection,
        runId: String,
        node: String,
        logicalNode: String,
        opcuaNode: String?,
        value: String?,
        allowed: Boolean,
        ruleId: String?,
        outcome: AuditOutcome,
        atMillis: Long,
        cmdId: String?,
    ) {
        c.prepareStatement(
            "INSERT INTO command_audit(run_id,node,logical_node,opcua_node,value,allowed,rule_id,outcome,at_millis,cmd_id) " +
            "VALUES (?,?,?,?,?,?,?,?,?,?)"
        ).use { ps ->
            ps.setString(1, runId)
            ps.setString(2, node)
            ps.setString(3, logicalNode)
            ps.setString(4, opcuaNode)
            ps.setString(5, value)
            ps.setBoolean(6, allowed)
            ps.setString(7, ruleId)
            ps.setString(8, outcome.name)
            ps.setLong(9, atMillis)
            ps.setString(10, cmdId)
            ps.executeUpdate()
        }
    }
}
