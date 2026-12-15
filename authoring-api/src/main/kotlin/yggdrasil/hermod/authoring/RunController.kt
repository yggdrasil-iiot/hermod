package yggdrasil.hermod.authoring

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import yggdrasil.hermod.registry.RunStore
import yggdrasil.hermod.registry.WorkflowStore
import yggdrasil.hermod.runtime.WorkflowInput
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import java.util.UUID

data class RunRequest(
    val runId: String? = null,
    val failAtBlockId: String? = null,
    val slowMs: Long = 0,
    val interactive: Boolean = false,
    val engine: String = "temporal",   // v0.6a: per-run engine selection ("temporal" | "conductor")
)

@RestController
@RequestMapping("/api")
class RunController(
    private val store: WorkflowStore,
    private val runStore: RunStore,
    private val router: EngineRouter,    // routes each call to the per-run engine's EnginePort (lazy per engine)
    private val reconciler: RunReconciler,   // durable archive: lazy reconcile on first terminal observation + isFrozen
    private val executions: ExecutionService, // R01: execution instances + Idempotency-Key
) {
    private val log = org.slf4j.LoggerFactory.getLogger(RunController::class.java)
    private val mapper = jacksonObjectMapper()   // RunController had no Jackson mapper; needed to serialize params_json

    @PostMapping("/workflows/{name}/{version}/run")
    fun run(@PathVariable name: String, @PathVariable version: String,
            @RequestHeader(name = ExecutionService.HEADER, required = false) key: String?,
            @RequestBody(required = false) req: RunRequest?): ResponseEntity<Any> {
        if (key.isNullOrBlank()) return ExecutionService.keyRequired()              // R01 D5
        if (store.get(name, version) == null) return ResponseEntity.notFound().build()
        val engine = req?.engine ?: "temporal"
        // Temporal takes the caller's workflow id; Conductor generates its own, so no id is known before the start.
        val runIdHint = if (engine == "conductor") null else req?.runId ?: UUID.randomUUID().toString()
        val wfName = "$name@$version"
        val outcome = executions.start(key, "RUN", wfName, engine, runIdHint, wfName) { instanceId ->
            // start returns the engine-effective workflowId (Conductor generates its own); record THAT id so queries resolve.
            router.port(engine).start(runIdHint ?: UUID.randomUUID().toString(), WorkflowInput(
                failAtBlockId = req?.failAtBlockId, slowMs = req?.slowMs ?: 0,
                workflowName = wfName, slowAtBlockId = null,
                interactive = req?.interactive ?: false,
                executionInstanceId = instanceId,
            ))
        }
        if (outcome !is ExecutionService.Outcome.Started) return ExecutionService.refusal(outcome)
        try {
            runStore.record(outcome.runId, name, version, mapper.writeValueAsString(req ?: RunRequest()), engine,
                outcome.executionInstanceId)
        } catch (e: Exception) {
            log.warn("run {} started but was not recorded in run_index: {}", outcome.runId, e.toString())
        }
        return ResponseEntity.ok(ExecutionService.body(outcome))
    }

    @GetMapping("/runs")
    fun list(): List<RunSummary> = runStore.list().map { r ->
        val status = statusOrUnknown(r.runId)
        val awaiting = if (!RunStatus.isTerminal(status)) awaitingApprovalOf(r.runId, r.engine) else false
        RunSummary(r.runId, r.workflowName, r.workflowVersion, r.startedAtEpochMs, status, r.engine, awaiting, r.compOutcome)
    }

    // Best-effort: a query failure => not awaiting (never an error), matching statusOrUnknown's posture.
    private fun awaitingApprovalOf(runId: String, engine: String): Boolean =
        try { RunStatus.isAwaitingApproval(router.port(engine).queryNodeStates(runId)) }
        catch (e: Exception) { false }

    private fun statusOrUnknown(runId: String): String {
        val row = runStore.get(runId)
        if (row?.finalStatus != null) {
            // Archived. final_status is write-once/immutable → always serve it RAW from the DB.
            // BUT while still within the grace window (not yet frozen), keep driving reconcile so the node/comp
            // SNAPSHOTS converge to the final live state. This matters for Conductor: its compensation lands in
            // comp_ledger AFTER the main run is terminal, so the first terminal observation captures a partial
            // timeline; the read path (a watched run is polled via GET /api/runs ~1.5s) progressively completes
            // the durable snapshot before it freezes — independent of the background @Scheduled sweep.
            if (!reconciler.isFrozen(row)) reconciler.reconcile(runId)
            return row.finalStatus!!
        }
        return try {
            val s = router.port(runStore.engineOf(runId)).queryStatus(runId)
            if (RunStatus.isTerminal(s)) reconciler.reconcile(runId)      // lazy archive on first terminal observation
            s
        } catch (e: Exception) {
            log.warn("status query failed for run {}: {}", runId, e.toString())  // best-effort; aged/down != error
            "UNKNOWN"
        }
    }

    @GetMapping("/runs/{runId}")
    fun status(@PathVariable runId: String, @RequestParam(required = false) wait: Boolean = false): Map<String, Any> {
        val port = router.port(runStore.engineOf(runId))
        return if (wait) port.awaitResult(runId).let { mapOf("completed" to it.completed, "compensatedInReverseOrder" to it.compensatedInReverseOrder) }
        else mapOf("status" to statusOrUnknown(runId))
    }

    @GetMapping("/runs/{runId}/nodes")
    fun nodeStates(@PathVariable runId: String): Map<String, String> {
        val row = runStore.get(runId)
        if (row != null && reconciler.isFrozen(row)) return runStore.readNodeStates(runId)   // archived snapshot
        return try { router.port(runStore.engineOf(runId)).queryNodeStates(runId) } catch (e: Exception) {
            log.warn("node-state query failed for run {}: {}", runId, e.toString())  // diagnose real faults; empty != "nothing running"
            // fall back to any persisted snapshot before giving up empty
            runStore.readNodeStates(runId).ifEmpty { emptyMap() }
        }
    }

    @GetMapping("/runs/{runId}/compensation")
    fun compensation(@PathVariable runId: String): List<yggdrasil.hermod.runtime.CompensationEvent> {
        val row = runStore.get(runId)
        if (row != null && reconciler.isFrozen(row)) return runStore.readCompEvents(runId).map { it.toEvent() }
        return try { router.port(runStore.engineOf(runId)).queryCompensationTimeline(runId) } catch (e: Exception) {
            log.warn("compensation query failed for run {}: {}", runId, e.toString())  // best-effort; empty != "no compensation"
            runStore.readCompEvents(runId).map { it.toEvent() }   // fall back to snapshot if present
        }
    }

    @PostMapping("/runs/{runId}/approve") fun approve(@PathVariable runId: String) { router.port(runStore.engineOf(runId)).signalApproval(runId) }
    @PostMapping("/runs/{runId}/reject")  fun reject(@PathVariable runId: String, @RequestBody(required = false) body: Map<String, String>?) {
        router.port(runStore.engineOf(runId)).signalReject(runId, body?.get("reason") ?: "rejected")
    }
    // R01 D4: a Temporal retry resumes the run's execution; a Conductor retry is a full re-run as a new execution.
    // Either way the run is alive again under the same runId, so ExecutionService drops the prior terminal archive
    // (else the write-once final_status from the failed attempt masks the re-run as terminal). For Temporal a
    // parked retry never went terminal (final_status is null), so that is a benign no-op.
    @PostMapping("/runs/{runId}/retry") fun retry(@PathVariable runId: String,
                                                  @RequestHeader(name = ExecutionService.HEADER, required = false) key: String?,
                                                  @RequestBody(required = false) body: Map<String, String>?): ResponseEntity<Any> {
        if (key.isNullOrBlank()) return ExecutionService.keyRequired()              // R01 D5
        val outcome = executions.retry(key, runId, body?.get("nodeId") ?: "")
        return if (outcome is ExecutionService.Outcome.Started) ResponseEntity.ok(ExecutionService.body(outcome))
               else ExecutionService.refusal(outcome)
    }
    @PostMapping("/runs/{runId}/abort") fun abort(@PathVariable runId: String) { router.port(runStore.engineOf(runId)).signalAbort(runId) }
}

// edge mapping (boundary): :registry CompEventRow -> :runtime CompensationEvent
private fun yggdrasil.hermod.registry.RunStore.CompEventRow.toEvent() =
    yggdrasil.hermod.runtime.CompensationEvent(idx, nodeId, blockId, version, outcome, atMillis)
