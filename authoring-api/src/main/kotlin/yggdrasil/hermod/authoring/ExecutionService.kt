package yggdrasil.hermod.authoring

import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Component
import yggdrasil.hermod.registry.ExecutionLedger
import yggdrasil.hermod.registry.ExecutionLedger.Claim
import yggdrasil.hermod.registry.ExecutionLedger.State
import yggdrasil.hermod.registry.RunStore
import yggdrasil.hermod.runtime.RetryRefused

/**
 * Issues and links execution instances around engine calls (docs/contracts/r01-execution-instance.md).
 *
 * - A start claims the request id and issues an instance (PENDING_START) before the engine is called, then
 *   marks it ACTIVE with the engine's run id (D3).
 * - A resume (Temporal retry) links the request id to the run's current instance (D4).
 * - A full re-run (Conductor retry) issues a new instance, checks the stored id, sends the re-run carrying it, and
 *   makes it the run's current instance (D4, D10). The earlier instance and its ledger rows stay.
 * - A repeated request id answers with the instance already linked to it and calls the engine at most once (D5).
 *   A start or re-run left PENDING_START (the process died between the database write and the engine's answer) is
 *   recovered by the same request id after [pendingQuietMs]: Hermod asks the engine whether it was started.
 */
@Component
class ExecutionService(
    private val ledger: ExecutionLedger,
    private val runStore: RunStore,
    private val router: EngineRouter,
) {
    private val log = org.slf4j.LoggerFactory.getLogger(ExecutionService::class.java)
    internal var now: () -> Long = System::currentTimeMillis
    internal var pendingQuietMs: Long = 30_000

    sealed interface Outcome {
        data class Started(val runId: String, val executionInstanceId: String, val runGeneration: Long?,
                           val repeated: Boolean) : Outcome
        data class Busy(val activeExecutionInstanceId: String, val activeRunId: String?) : Outcome
        data class InProgress(val executionInstanceId: String) : Outcome
        data class KeyReused(val action: String, val target: String) : Outcome
        data class Refused(val executionInstanceId: String, val reason: String) : Outcome
        data object NotTerminal : Outcome
        data object NotFound : Outcome
    }

    /**
     * Starts [target] once per [key]. [launch] calls the engine with the issued instance id and returns the engine's
     * run id; it runs only for a new claim or to recover a start that never reached the engine.
     */
    fun start(key: String, action: String, target: String, engine: String, runIdHint: String?,
              workflowName: String, launch: (executionInstanceId: String) -> String): Outcome {
        for (attempt in 0..1) {
            when (val c = ledger.claimStart(key, action, target, runIdHint)) {
                is Claim.Issued -> {
                    val id = c.instance.id
                    val runId = try { launch(id) } catch (e: Exception) { ledger.abandon(key, id); throw e }
                    ledger.markStarted(id, runId)
                    return Outcome.Started(runId, id, c.instance.runGeneration, repeated = false)
                }
                is Claim.Repeat -> {
                    if (c.request.action != action || c.request.target != target)
                        return Outcome.KeyReused(c.request.action, c.request.target)
                    val inst = c.instance ?: return Outcome.InProgress(c.request.executionInstanceId)
                    if (inst.state != State.PENDING_START) return started(inst, repeated = true)
                    if (!quiet(inst)) return Outcome.InProgress(inst.id)
                    // Recovery (D3): adopt the run if the engine has it, else start it now under the same instance.
                    val port = router.port(engine)
                    val runId = port.findStarted(inst.runId, workflowName, inst.id) ?: launch(inst.id)
                    ledger.markStarted(inst.id, runId)
                    return Outcome.Started(runId, inst.id, inst.runGeneration, repeated = true)
                }
                is Claim.Busy -> if (attempt == 0 && endIfTerminal(c.active)) continue
                                 else return Outcome.Busy(c.active.id, c.active.runId)
                is Claim.Linked -> error("a start never links")
            }
        }
        error("unreachable")
    }

    /** Retries [runId] once per [key]: a resume for Temporal, a full re-run as a new instance for Conductor. */
    fun retry(key: String, runId: String, nodeId: String): Outcome {
        val row = runStore.get(runId) ?: return Outcome.NotFound
        val port = router.port(row.engine)
        val current = row.executionInstanceId

        if (!port.retryStartsNewExecution) {
            return when (val c = ledger.claimResume(key, runId, current ?: ExecutionLedger.legacyId(runId))) {
                is Claim.Linked -> {
                    try { port.signalRetry(runId, nodeId) } catch (e: Exception) { ledger.releaseResume(key); throw e }
                    runStore.clearArchive(runId)
                    Outcome.Started(runId, c.executionInstanceId, ledger.get(c.executionInstanceId)?.runGeneration, false)
                }
                is Claim.Repeat -> repeatRetry(c, runId) { inst -> started(inst, repeated = true) }
                    ?: Outcome.Started(runId, c.request.executionInstanceId, null, repeated = true)
                else -> error("a resume only links or repeats")
            }
        }

        // Full re-run. A repeated key is answered before the engine is asked anything else.
        ledger.request(key)?.let { req ->
            return handleRepeatedRerun(Claim.Repeat(req, ledger.get(req.executionInstanceId)), runId, row)
        }
        if (!RunStatus.isTerminal(port.queryStatus(runId))) return Outcome.NotTerminal
        return when (val c = ledger.claimRerun(key, runId, current)) {
            is Claim.Issued -> sendRerun(c.instance.id, runId, current)
            is Claim.Repeat -> handleRepeatedRerun(c, runId, row)
            is Claim.Busy -> Outcome.Busy(c.active.id, c.active.runId)
            is Claim.Linked -> error("a re-run never links")
        }
    }

    private fun handleRepeatedRerun(c: Claim.Repeat, runId: String, row: RunStore.Row): Outcome =
        repeatRetry(c, runId) { inst ->
            when (inst.state) {
                State.ACTIVE, State.ENDED -> started(inst, repeated = true)
                State.REFUSED -> Outcome.Refused(inst.id, inst.refusal ?: "refused")
                State.PENDING_START -> when {
                    !quiet(inst) -> Outcome.InProgress(inst.id)
                    // Recovery (D3): the re-run reached the engine if the run already carries this instance's id.
                    router.port(row.engine).findStarted(runId, "${row.workflowName}@${row.workflowVersion}", inst.id) != null -> {
                        adopt(inst.id, runId); started(ledger.get(inst.id)!!, repeated = true)
                    }
                    else -> sendRerun(inst.id, runId, inst.previousInstanceId)
                }
            }
        } ?: Outcome.InProgress(c.request.executionInstanceId)

    private inline fun repeatRetry(c: Claim.Repeat, runId: String, onInstance: (ExecutionLedger.Instance) -> Outcome): Outcome? {
        if (c.request.action != "RETRY" || c.request.target != runId) return Outcome.KeyReused(c.request.action, c.request.target)
        return c.instance?.let(onInstance)
    }

    // D10: read the issued id back, check it before sending, and refuse (send nothing) when it is missing or stale.
    private fun sendRerun(instanceId: String, runId: String, previous: String?): Outcome {
        val stored = ledger.get(instanceId)
        val problem = when {
            stored == null -> "execution instance $instanceId is not stored"
            stored.state != State.PENDING_START -> "execution instance $instanceId is ${stored.state}, not PENDING_START"
            stored.id == previous -> "execution instance $instanceId is the run's earlier instance"
            else -> null
        }
        if (problem != null) { ledger.refuse(instanceId, problem); return Outcome.Refused(instanceId, problem) }
        try { router.port(runStore.engineOf(runId)).rerun(runId, stored!!.id) }
        catch (e: RetryRefused) {
            ledger.refuse(instanceId, e.message ?: "refused")
            log.warn("re-run of {} refused: {}", runId, e.message)
            return Outcome.Refused(instanceId, e.message ?: "refused")
        }
        adopt(instanceId, runId)
        return started(ledger.get(instanceId)!!, repeated = false)
    }

    private fun adopt(instanceId: String, runId: String) {
        ledger.markStarted(instanceId, runId)
        runStore.setExecutionInstance(runId, instanceId)
        // The run is alive again under the same runId: drop the earlier terminal archive so it is tracked live.
        runStore.clearArchive(runId)
    }

    private fun started(inst: ExecutionLedger.Instance, repeated: Boolean) =
        Outcome.Started(inst.runId ?: "", inst.id, inst.runGeneration, repeated)

    private fun quiet(inst: ExecutionLedger.Instance) = now() - inst.createdAtEpochMs >= pendingQuietMs

    // An active instance whose run the engine already reports terminal (the reconciler has not seen it yet).
    private fun endIfTerminal(active: ExecutionLedger.Instance): Boolean {
        val runId = active.runId ?: return false
        if (active.state != State.ACTIVE) return false
        return try {
            if (RunStatus.isTerminal(router.port(runStore.engineOf(runId)).queryStatus(runId))) { ledger.end(active.id); true }
            else false
        } catch (e: Exception) { false }
    }

    companion object {
        const val HEADER = "Idempotency-Key"

        fun keyRequired(): ResponseEntity<Any> =
            ResponseEntity.badRequest().body(mapOf("error" to "idempotency-key-required", "header" to HEADER))

        /** HTTP form of an [Outcome] other than [Outcome.Started]. */
        fun refusal(o: Outcome): ResponseEntity<Any> = when (o) {
            is Outcome.Busy -> ResponseEntity.status(HttpStatus.CONFLICT).body(mapOf(
                "error" to "execution-active", "activeExecutionInstanceId" to o.activeExecutionInstanceId,
                "activeRunId" to o.activeRunId))
            is Outcome.InProgress -> ResponseEntity.status(HttpStatus.CONFLICT).body(mapOf(
                "error" to "request-in-progress", "executionInstanceId" to o.executionInstanceId))
            is Outcome.KeyReused -> ResponseEntity.unprocessableEntity().body(mapOf(
                "error" to "idempotency-key-reused", "action" to o.action, "target" to o.target))
            is Outcome.Refused -> ResponseEntity.status(HttpStatus.CONFLICT).body(mapOf(
                "error" to "rerun-refused", "executionInstanceId" to o.executionInstanceId, "reason" to o.reason))
            Outcome.NotTerminal -> ResponseEntity.status(HttpStatus.CONFLICT).body(mapOf("error" to "run-not-terminal"))
            Outcome.NotFound -> ResponseEntity.notFound().build()
            is Outcome.Started -> error("not a refusal")
        }

        fun body(o: Outcome.Started): Map<String, Any?> = buildMap {
            put("runId", o.runId); put("executionInstanceId", o.executionInstanceId)
            o.runGeneration?.let { put("runGeneration", it) }
        }
    }
}
