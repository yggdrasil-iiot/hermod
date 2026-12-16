package yggdrasil.hermod.authoring

import com.netflix.conductor.client.http.ConductorClient
import yggdrasil.hermod.compiler.WorkflowCompiler
import yggdrasil.hermod.compiler.conductor.ConductorBackend
import yggdrasil.hermod.conductor.CompLedger
import yggdrasil.hermod.conductor.ConductorDeployer
import yggdrasil.hermod.conductor.ConductorNodeStates
import yggdrasil.hermod.conductor.ConductorStarter
import yggdrasil.hermod.registry.Registry
import yggdrasil.hermod.registry.WorkflowStore
import yggdrasil.hermod.runtime.CompensationEvent
import yggdrasil.hermod.runtime.EnginePort
import yggdrasil.hermod.runtime.WorkflowInput
import yggdrasil.hermod.runtime.WorkflowOutput

/**
 * Conductor-backed EnginePort. Lives in the :authoring-api edge so :conductor-runtime stays 0-temporal.
 * start/queryStatus/approve/reject/awaitResult, node-state lighting (v0.6b), compensation timeline (v0.6c),
 * and retry/abort (v0.6d) are all real implementations.
 *
 * Limitation: the Conductor workflow name is the bare `def.name` (not name@version), so a Conductor def isn't
 * hermod-version-keyed like Temporal's `name@version`. Fine for the single-version slice; multi-version is future.
 */
class ConductorEnginePort(
    private val client: ConductorClient,
    private val store: WorkflowStore,
    private val registry: Registry,
    private val ledger: CompLedger,
    // Test-only fault hooks (fault_inject rows), honoured only when HERMOD_FAULT_INJECT is set, as for the workers.
    private val faultInject: Boolean = System.getenv("HERMOD_FAULT_INJECT") != null,
) : EnginePort {
    private val starter = ConductorStarter(client)
    private val deployer = ConductorDeployer(client)
    private val deployed = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()  // per-process dedupe

    override fun start(workflowId: String, input: WorkflowInput): String {
        val (name, version) = parse(input.workflowName)        // "name@version"
        ensureDeployed(name, version)
        // Mirror ConductorCtl's start input: rows seed + workflowId placeholder + fault hooks.
        val ext = buildMap<String, Any?> {
            put("rows", emptyList<Any?>()); put("workflowId", "")
            input.executionInstanceId?.let { put(CompLedger.INPUT_KEY, it) }   // R01 D10: keys the comp_ledger rows
            input.failAtBlockId?.let { put("_failAtBlockId", it) }
            if (input.slowMs > 0) put("_slowMs", input.slowMs.toString())
        }
        return starter.start(name, ext)   // Conductor server generates + returns the workflowId
    }

    private fun ensureDeployed(name: String, version: String) {
        val key = "$name@$version"
        if (!deployed.add(key)) return                          // already deployed this process
        val def = store.get(name, version) ?: error("workflow $key not found")
        val ir = WorkflowCompiler.compile(def, registry)
        deployer.deploy(ConductorBackend.emitBundle(ir))        // idempotent overwrite-by-name on the server
    }

    override fun queryStatus(workflowId: String): String = starter.getWorkflow(workflowId).status.name

    override fun signalApproval(workflowId: String) { starter.approve(workflowId) }
    override fun signalReject(workflowId: String, reason: String) { starter.reject(workflowId, reason) }

    override fun awaitResult(workflowId: String): WorkflowOutput {
        val wf = starter.awaitTerminal(workflowId, timeoutMs = 120_000)
        return WorkflowOutput(completed = wf.status.name == "COMPLETED", compensatedInReverseOrder = emptyList())
    }

    // --- v0.6b/d: forward node states + COMPENSATED overlay, but the overlay applies ONLY when the main run is
    //     FAILED/TERMINATED (post-retry a COMPLETED run must not show the prior failure's stale COMPENSATED).
    override fun queryNodeStates(workflowId: String): Map<String, String> {
        val main = starter.getWorkflow(workflowId)
        val failed = main.status.name == "FAILED" || main.status.name == "TERMINATED"
        val comp = if (failed) {
            val compName = "${main.workflowName}-compensation"
            starter.findCompensationWorkflowId(workflowId, compName, timeoutMs = 0)
                ?.let { starter.getWorkflow(it) }
        } else null
        return ConductorNodeStates.nodeStates(main, comp)
    }

    // The timeline of the run's current execution: the id its input carries now (a full re-run replaced it), or
    // the legacy id for a run started before R01. Earlier executions keep their own rows (R01 D10).
    override fun queryCompensationTimeline(workflowId: String): List<CompensationEvent> {
        val instance = starter.executionInstanceOf(workflowId) ?: CompLedger.legacyInstanceId(workflowId)
        return timelineOf(instance)
    }

    // H2 item 9: the timeline of the named execution, never the run's current one. A legacy slot ("legacy:<runId>",
    // a run recorded before R01) maps to the comp ledger's own legacy id for that workflow.
    override fun queryCompensationTimeline(workflowId: String, executionInstanceId: String): List<CompensationEvent> =
        timelineOf(if (executionInstanceId.startsWith("legacy:")) CompLedger.legacyInstanceId(workflowId) else executionInstanceId)

    private fun timelineOf(instance: String): List<CompensationEvent> {
        // Test-only (H2-01/H2-03 compound test): a 'comp-query' fault keyed by the execution instance id, or by '*'
        // for every execution, makes the compensation history query fail as a database outage would.
        if (faultInject && (ledger.isFaultArmed(instance, FAULT_COMP_QUERY) || ledger.isFaultArmed("*", FAULT_COMP_QUERY)))
            throw IllegalStateException("injected fault: compensation history query failed for $instance")
        return ledger.readTimeline(instance).map {
            CompensationEvent(it.index, it.nodeId, it.blockId, it.version, it.outcome, it.atMillis)
        }
    }

    // Conductor retry is a whole-run re-run (no PARKED node), which R01 D4 makes a new execution.
    override val retryStartsNewExecution: Boolean get() = true

    override fun signalRetry(workflowId: String, nodeId: String) {
        throw UnsupportedOperationException("a Conductor retry is a full re-run; use rerun with a new execution instance")
    }

    // The re-run reuses the SAME workflowId. Its rows go under the new execution id, so the earlier execution's
    // compensation rows stay as they are (no clearForWorkflow, R01 D10).
    override fun rerun(workflowId: String, executionInstanceId: String) {
        // Test-only (H2-03): a 'rerun-id' fault replaces the id right before the re-run is built, so the gate can show
        // that a missing id or the earlier execution's id stops rerunWorkflow from being sent.
        val id = when {
            !faultInject -> executionInstanceId
            ledger.isFaultArmed("missing", FAULT_RERUN_ID) -> ""
            ledger.isFaultArmed("stale", FAULT_RERUN_ID) -> starter.executionInstanceOf(workflowId) ?: executionInstanceId
            else -> executionInstanceId
        }
        try { starter.rerunFromStart(workflowId, id) }
        catch (e: yggdrasil.hermod.conductor.RerunRefused) { throw yggdrasil.hermod.runtime.RetryRefused(e.message ?: "re-run refused") }
    }

    // A re-run keeps the workflowId, so it reached Conductor if the run's input now carries the instance id. A start
    // gets its id from Conductor, so it is looked up by correlation id.
    override fun findStarted(runIdHint: String?, workflowName: String, executionInstanceId: String): String? =
        if (runIdHint != null) runIdHint.takeIf { starter.executionInstanceOf(it) == executionInstanceId }
        else starter.findByExecutionInstance(parse(workflowName).first, executionInstanceId)
    override fun signalAbort(workflowId: String) {
        starter.abortWithCompensation(workflowId, reason = "operator abort")
    }

    private fun parse(nameAtVersion: String): Pair<String, String> {
        val i = nameAtVersion.lastIndexOf('@'); return nameAtVersion.substring(0, i) to nameAtVersion.substring(i + 1)
    }

    companion object {
        /** fault_inject phase: the compensation history query of the keyed execution instance (or '*') fails. */
        const val FAULT_COMP_QUERY = "comp-query"
        /** fault_inject phase: key 'missing' sends an empty id, key 'stale' the run's earlier id, into the re-run. */
        const val FAULT_RERUN_ID = "rerun-id"
    }
}
