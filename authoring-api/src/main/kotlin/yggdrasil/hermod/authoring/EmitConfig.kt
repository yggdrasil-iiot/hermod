package yggdrasil.hermod.authoring

import com.zaxxer.hikari.HikariDataSource
import yggdrasil.hermod.authoring.emit.GovernanceEventEmitter
import yggdrasil.hermod.authoring.emit.SparkplugEdgeSession
import yggdrasil.hermod.opcua.CanonicalSetpoints
import yggdrasil.hermod.opcua.emit.GovernedNode
import yggdrasil.hermod.opcua.emit.PahoEdgeNodeTransport
import yggdrasil.hermod.registry.ExecutionLedger
import yggdrasil.hermod.registry.GovernanceEventLedger
import yggdrasil.hermod.registry.RunStore
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Outbound governance-event surface wiring (spec 2026-07-01 §3.7). Mirrors [RegistryConfig]'s style:
 * reads `HERMOD_*` via System.getenv INSIDE the @Bean methods. When `HERMOD_EMIT_MODE` is unset the
 * session/emitter beans are null → RunReconciler's nullable emitter stays null → the reconcile path is
 * byte-identical to today (no session constructed, no broker connect). The `governance_event` ledger
 * (R01 D6, D8) is always available (cheap, lazy connection); the recovery API reads it too.
 */
@Configuration
class EmitConfig {
    private fun on() = System.getenv("HERMOD_EMIT_MODE") != null

    @Bean fun governanceEventLedger(ds: HikariDataSource): GovernanceEventLedger = GovernanceEventLedger { ds.connection }

    // Only the leading control plane connects. On the others publishNdata answers false, so an event they store stays
    // unsent until the leader's sweep sends it.
    @Bean(destroyMethod = "") fun edgeSession(cs: CanonicalSetpoints?, leader: ControlLeader): SparkplugEdgeSession? {
        if (!on()) return null
        val group = System.getenv("HERMOD_EMIT_GROUP") ?: "Hermod"
        val edge  = System.getenv("HERMOD_EMIT_EDGE") ?: "Governance"
        val url   = System.getenv("HERMOD_EMIT_MQTT_URL") ?: error("HERMOD_EMIT_MQTT_URL required when HERMOD_EMIT_MODE is on")
        val transport = PahoEdgeNodeTransport(url, "hermod-$group-$edge")
        return SparkplugEdgeSession(transport, group, edge, { birthNodes(cs) }).also { session ->
            leader.onChange { term -> if (term == null) session.close() else session.start(term) }
        }
    }

    @Bean fun governanceEmitter(
        session: SparkplugEdgeSession?, events: GovernanceEventLedger, executions: ExecutionLedger, cs: CanonicalSetpoints?,
    ): GovernanceEventEmitter? =
        if (session == null) null
        else GovernanceEventEmitter(session, events, { slotOf(it, executions) }, { stagedNodes(cs) })

    companion object {
        /**
         * The execution instance an event of [row] belongs to: the run's current instance with its stream and
         * generation, or `legacy:<runId>` (no stream, no generation) for a run started before R01.
         */
        fun slotOf(row: RunStore.Row, executions: ExecutionLedger): GovernanceEventLedger.Slot {
            val id = row.executionInstanceId ?: return GovernanceEventLedger.Slot(ExecutionLedger.legacyId(row.runId), null, row.runId, null)
            val inst = executions.get(id)
            return GovernanceEventLedger.Slot(id, inst?.streamId, row.runId, inst?.runGeneration)
        }
    }

    // desired canonical value → GovernedNode; outcome differs by context (RECONCILING vs NBIRTH last-known).
    // No published canonical (cs == null) → no governed nodes to announce.
    private fun stagedNodes(cs: CanonicalSetpoints?): List<GovernedNode> =
        cs?.let { c -> c.keys().mapNotNull { c.byKey(it) }.map { GovernedNode(it.key, it.desired, "STAGED", it.nodeId) } }.orEmpty()
    private fun birthNodes(cs: CanonicalSetpoints?): List<GovernedNode> =
        cs?.let { c -> c.keys().mapNotNull { c.byKey(it) }.map { GovernedNode(it.key, it.desired, "UNKNOWN", it.nodeId) } }.orEmpty()
}
