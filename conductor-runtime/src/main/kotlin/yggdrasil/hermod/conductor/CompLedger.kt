package yggdrasil.hermod.conductor

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import java.sql.Connection

data class LedgerRow(val nodeId: String, val blockId: String, val version: String, val boundState: Map<String, String>)

data class CompTimelineRow(
    val index: Int, val nodeId: String, val blockId: String,
    val version: String, val outcome: String, val atMillis: Long,
)

/**
 * Externalizes saga state Conductor's failureWorkflow cannot carry. Keyed by (execution instance id, node id)
 * (R01 D10): exactly one row per compensable node per execution, so parallel branches (even sharing a blockId)
 * never collide, and a full re-run under the same Conductor workflowId writes its own rows next to the earlier
 * execution's instead of replacing them. The workflow id is kept on each row for diagnosis only.
 * Constructor: [conn] returns a fresh Connection per call (closed via use {}).
 */
class CompLedger(private val conn: () -> Connection) {
    private val mapper = ObjectMapper().registerKotlinModule()

    fun append(
        executionInstanceId: String, workflowId: String, nodeId: String,
        blockId: String, version: String, boundState: Map<String, String>,
    ) = conn().use { c ->
        c.prepareStatement(
            "INSERT INTO comp_ledger(execution_instance_id, workflow_id, node_id, block_id, version, bound_state) " +
                "VALUES (?, ?, ?, ?, ?, ?::jsonb) ON CONFLICT (execution_instance_id, node_id) DO NOTHING"
        ).use { ps ->
            ps.setString(1, executionInstanceId)
            ps.setString(2, workflowId)
            ps.setString(3, nodeId)
            ps.setString(4, blockId)
            ps.setString(5, version)
            ps.setString(6, mapper.writeValueAsString(boundState))
            ps.executeUpdate()
        }
    }

    /** The uncompensated row for (executionInstanceId, nodeId), or null if none / already compensated. */
    fun readForCompensation(executionInstanceId: String, nodeId: String): LedgerRow? =
        conn().use { c ->
            c.prepareStatement(
                "SELECT node_id, block_id, version, bound_state FROM comp_ledger " +
                    "WHERE execution_instance_id = ? AND node_id = ? AND NOT compensated"
            ).use { ps ->
                ps.setString(1, executionInstanceId)
                ps.setString(2, nodeId)
                ps.executeQuery().use { rs ->
                    if (!rs.next()) null
                    else LedgerRow(
                        rs.getString(1),
                        rs.getString(2),
                        rs.getString(3),
                        (mapper.readValue(rs.getString(4), Map::class.java))
                            .entries.associate { (k, v) -> k.toString() to v.toString() }
                    )
                }
            }
        }

    /** Mark (execution, node) compensated with its outcome + time, assigning the execution's next reverse-topo idx.
     *  Conductor runs compensate tasks sequentially per failureWorkflow, so MAX(idx)+1 is race-free. */
    fun recordResult(executionInstanceId: String, nodeId: String, outcome: String, atMillis: Long) =
        conn().use { c ->
            c.prepareStatement(
                "UPDATE comp_ledger SET compensated = true, outcome = ?, at_millis = ?, " +
                    "idx = (SELECT COALESCE(MAX(idx), -1) + 1 FROM comp_ledger " +
                    "WHERE execution_instance_id = ? AND idx IS NOT NULL) " +
                    "WHERE execution_instance_id = ? AND node_id = ?"
            ).use { ps ->
                ps.setString(1, outcome); ps.setLong(2, atMillis)
                ps.setString(3, executionInstanceId); ps.setString(4, executionInstanceId); ps.setString(5, nodeId)
                ps.executeUpdate()
            }
        }

    /** Ordered compensation results of one execution (reverse-topo). Best-effort: [] if none. */
    fun readTimeline(executionInstanceId: String): List<CompTimelineRow> =
        conn().use { c ->
            c.prepareStatement(
                "SELECT idx, node_id, block_id, version, outcome, at_millis FROM comp_ledger " +
                    "WHERE execution_instance_id = ? AND compensated ORDER BY idx"
            ).use { ps ->
                ps.setString(1, executionInstanceId)
                ps.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) add(
                            CompTimelineRow(rs.getInt(1), rs.getString(2), rs.getString(3),
                                rs.getString(4), rs.getString(5), rs.getLong(6))
                        )
                    }
                }
            }
        }

    /**
     * Brings an existing comp_ledger to the R01 shape without losing rows (R01 D9): rows written before R01 get
     * execution instance id `legacy:<workflow_id>` and stay out of every new execution. Idempotent; creates the
     * table when it is missing. app/schema.sql still drops and recreates the table, for an empty test database only.
     */
    fun migrate() = conn().use { c ->
        val sql = javaClass.getResourceAsStream("/comp-ledger-r01.sql")!!.bufferedReader().readText()
        c.createStatement().use { it.execute(sql) }
    }

    /** Test-only: is a compensate-phase fault armed for this block? Missing fault_inject table -> false. */
    fun isCompensateFaultArmed(blockId: String): Boolean = isFaultArmed(blockId, "compensate")

    /**
     * Test-only: is a fault armed for [key] in [phase]? Missing fault_inject table -> false. The fault_inject table
     * keeps the column name block_id; phases other than forward/compensate key it by what the phase names (for
     * example an execution instance id).
     */
    fun isFaultArmed(key: String, phase: String): Boolean =
        runCatching {
            conn().use { c ->
                c.prepareStatement("SELECT 1 FROM fault_inject WHERE block_id = ? AND phase = ?").use { ps ->
                    ps.setString(1, key)
                    ps.setString(2, phase)
                    ps.executeQuery().use { rs -> rs.next() }
                }
            }
        }.getOrDefault(false)

    companion object {
        /** The execution instance id R01 D9 gives a run that started before R01 (its input carries none). */
        fun legacyInstanceId(workflowId: String) = "legacy:$workflowId"

        /** The workflow input key that carries the execution instance id into every Conductor task (R01 D10). */
        const val INPUT_KEY = "executionInstanceId"
    }
}
