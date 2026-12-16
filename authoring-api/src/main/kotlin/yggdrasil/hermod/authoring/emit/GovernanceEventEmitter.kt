package yggdrasil.hermod.authoring.emit

import yggdrasil.hermod.authoring.RunStatus
import yggdrasil.hermod.opcua.CommandAuditReader
import yggdrasil.hermod.opcua.emit.GovernanceEvent
import yggdrasil.hermod.opcua.emit.GovernedNode
import yggdrasil.hermod.registry.GovernanceEventLedger
import yggdrasil.hermod.registry.RunStore
import yggdrasil.hermod.runtime.EnginePort
import org.slf4j.LoggerFactory
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue

/**
 * Observes each run at the reconcile choke point and emits at most one governance event of each kind per execution
 * instance (R01 D6): RECONCILING on the first "reconciliation in-flight" observation, CONFIRMED or RECON_FAILED on
 * terminal. Every event is stored in the [GovernanceEventLedger] first, which issues its eventId and its position in
 * the stream; terminal is checked before RECONCILING so a late in-flight observation never emits out of order.
 * Fail-open: an emit failure never escapes observe.
 *
 * Redelivery: storing an event is not sending it. Only a successful hand-off to a connected MQTT client marks it
 * published; an event stored while the broker was unreachable is sent by [flushPending], which the reconciler sweep
 * calls, with its original eventId and timestamp. Delivery stays QoS 0 (Sparkplug B NDATA): a message the broker or
 * the network drops after the hand-off is not retried.
 *
 * Creation (H2 item 7): a run seen terminal leaves an `event_pending` row ([pendingFor], written with its final status).
 * [drainCreationPending], which the sweep also calls, decides and stores the terminal event of every pending execution
 * from the status and execution pinned in the row, frozen run or not. A failed compensation query keeps the row
 * pending; NONE is decided only from a timeline that was read and is empty.
 */
open class GovernanceEventEmitter(
    private val session: SparkplugEdgeSession,
    private val events: GovernanceEventLedger,
    private val slotOf: (RunStore.Row) -> GovernanceEventLedger.Slot,     // the run's current execution instance
    private val stagedSetpoints: () -> List<GovernedNode>,          // desired canonical → STAGED nodes
    private val summarize: (String) -> List<GovernedNode> = CommandAuditReader::summarize,
    private val now: () -> Long = System::currentTimeMillis,
    private val defRefFor: (String) -> String? = yggdrasil.hermod.opcua.ReconciliationProvenance::defRefFor,
) {
    private val log = LoggerFactory.getLogger(GovernanceEventEmitter::class.java)
    private val json = jacksonObjectMapper()

    /** Stores [ev] for [slot] and sends it. Null when the instance already has an event of that kind. */
    private fun store(slot: GovernanceEventLedger.Slot, ev: GovernanceEvent): GovernanceEvent? {
        val stored = events.append(slot, ev.type, ev.atMillis) { eventId, position ->
            json.writeValueAsString(withLedgerFields(ev, slot, eventId, position))
        } ?: return null
        return json.readValue<GovernanceEvent>(stored.eventJson)
    }

    private fun withLedgerFields(ev: GovernanceEvent, slot: GovernanceEventLedger.Slot, eventId: String, position: Long) =
        ev.copy(
            schemaVersion = GovernanceEventLedger.SCHEMA_VERSION, stream = slot.streamId, eventId = eventId,
            executionInstanceId = slot.executionInstanceId, runGeneration = slot.runGeneration,
            eventSequence = if (GovernanceEventLedger.isTerminal(ev.type)) 2 else 1, position = position,
        )

    private fun send(ev: GovernanceEvent) {
        if (session.publishNdata(ev)) events.markPublished(ev.eventId!!, now())
    }

    /** Sends stored events that never reached a connected client, in position order. Fail-open. */
    open fun flushPending(limit: Int = 100) {
        try {
            for (p in events.unpublished(limit)) {
                val ev = try { json.readValue<GovernanceEvent>(p.eventJson) }
                         catch (e: Exception) { log.warn("emit {} {} unreadable, not retried: {}", p.eventId, p.eventType, e.toString()); continue }
                if (!session.publishNdata(ev)) return          // still disconnected: keep the order, try next sweep
                events.markPublished(p.eventId, now())
            }
        } catch (e: Exception) { log.warn("emit flush skipped: {}", e.toString()) }
    }

    /** The pending row for [row] seen terminal with [status]: the execution it pins and what the event needs. */
    open fun pendingFor(row: RunStore.Row, status: String): GovernanceEventLedger.Pending =
        GovernanceEventLedger.Pending(slotOf(row), status, row.engine, wf(row))

    /**
     * Stores and sends the terminal event of every execution still pending creation, up to [limit]. [portOf] resolves
     * the engine named in the row. A failure keeps the row pending and is recorded on it. Fail-open.
     */
    open fun drainCreationPending(portOf: (String) -> EnginePort, limit: Int = 100) {
        try {
            for (p in events.creationPending(limit)) {
                val id = p.slot.executionInstanceId
                try {
                    if (events.has(id, terminal = true)) { events.releasePending(id); continue }
                    decideTerminal(p.slot, p.slot.runId, p.workflow, p.engine, p.finalStatus, portOf(p.engine))
                } catch (e: Exception) {
                    log.warn("emit pending {} ({}) not created yet: {}", id, p.slot.runId, e.toString())
                    try { events.creationFailed(id, e.toString()) } catch (_: Exception) {}
                }
            }
        } catch (e: Exception) { log.warn("emit pending drain skipped: {}", e.toString()) }
    }

    /** Logs the creation and publish backlogs when either is not empty. Fail-open. */
    open fun logBacklog() {
        try {
            val b = events.backlog()
            if (b.creation > 0 || b.publish > 0) log.info("emit backlog: {} pending creation, {} pending publish", b.creation, b.publish)
        } catch (e: Exception) { log.warn("emit backlog unavailable: {}", e.toString()) }
    }

    /** Called from RunReconciler.reconcile after the engine port is resolved. Fail-open. */
    open fun observe(runId: String, row: RunStore.Row, port: EnginePort) {
        try {
            val status = port.queryStatus(runId)
            val slot = slotOf(row)
            if (RunStatus.isTerminal(status)) {
                emitTerminal(runId, row, slot, status, port)
            } else if (inFlight(port.queryNodeStates(runId)) && !events.has(slot.executionInstanceId, terminal = true)) {
                emitReconciling(runId, row, slot)
            }
        } catch (e: Exception) { log.warn("emit observe {} skipped: {}", runId, e.toString()) }
    }

    // "reconciliation in-flight": at least one governed step has finished (a node is DONE) while the run
    // is still non-terminal (some node still RUNNING/PENDING/AWAITING_APPROVAL). A human gate reports the
    // distinct "AWAITING_APPROVAL" node-state (SagaWorkflowImpl.kt:75, B1) — it MUST count as in-flight, else
    // a run parked at the gate (all upstream DONE, the gate node the last non-terminal one) would suppress
    // RECONCILING for the whole human-paced parked window. ("PARKED" is a *failed*-node/operator-decision
    // state, not the approval gate.) RECONCILING signals "staged, reconciliation underway".
    private fun inFlight(nodeStates: Map<String, String>): Boolean {
        val states = nodeStates.values
        return states.any { it == "DONE" } && states.any { it == "RUNNING" || it == "PENDING" || it == "AWAITING_APPROVAL" }
    }

    private fun emitReconciling(runId: String, row: RunStore.Row, slot: GovernanceEventLedger.Slot) {
        if (events.has(slot.executionInstanceId, terminal = false)) return
        val ev = store(slot, GovernanceEvent("RECONCILING", runId, wf(row), row.engine,
            "IN_FLIGHT", "NONE", now(), stagedSetpoints(), defRef = defRefOrNull(runId))) ?: return
        // TOCTOU: a terminal may have been stored between observe()'s check and this one (reconcile runs on the
        // sweep thread AND HTTP threads). Re-check after storing so we never publish a RECONCILING after
        // CONFIRMED/RECON_FAILED went out on the wire. [GovernanceEventLedger.unpublished] leaves such an event out,
        // so the sweep does not send it later either.
        if (events.has(slot.executionInstanceId, terminal = true)) return
        send(ev)
    }

    private fun emitTerminal(runId: String, row: RunStore.Row, slot: GovernanceEventLedger.Slot, status: String, port: EnginePort) {
        if (events.has(slot.executionInstanceId, terminal = true)) return   // decided earlier; a pending send is the sweep's job
        decideTerminal(slot, runId, wf(row), row.engine, status, port)
    }

    // The terminal event of the execution [slot] pins, from [status] and that execution's own compensation timeline.
    // A timeline query that throws stores nothing (the pending row stays); an empty timeline that was read is NONE.
    private fun decideTerminal(slot: GovernanceEventLedger.Slot, runId: String, workflow: String, engine: String,
                               status: String, port: EnginePort) {
        val comp = RunStatus.summarizeCompOutcome(port.queryCompensationTimeline(runId, slot.executionInstanceId))
        val type = if (status.contains("COMPLETED") && comp == "NONE") "CONFIRMED" else "RECON_FAILED"
        // Per-node enrichment: summarize(runId) is now the PRIMARY path — command_audit is keyed by the
        // real workflow runId, so a run-keyed lookup returns this run's actual governed nodes/outcomes.
        // Fall back to the Git-canonical governed setpoints (desired value) tagged with the event outcome
        // only for a run that emitted no audit rows, so the event still carries the governed nodes the
        // consumer needs to correlate.
        val nodeOutcome = if (type == "CONFIRMED") "CONFIRMED" else "RESTORED"
        val nodes = summarize(runId).ifEmpty { stagedSetpoints().map { it.copy(outcome = nodeOutcome) } }
        store(slot, GovernanceEvent(type, runId, workflow, engine, status, comp, now(), nodes, defRef = defRefOrNull(runId)))
            ?.let(::send)
    }

    // defRef is optional enrichment: a failed lookup (DB unreachable, or
    // reconciliation_provenance missing because app/schema.sql was not applied) must drop the defRef, not the event.
    private fun defRefOrNull(runId: String): String? =
        try { defRefFor(runId) } catch (e: Exception) { log.warn("emit defRef {} unavailable, publishing without it: {}", runId, e.toString()); null }

    private fun wf(row: RunStore.Row) = "${row.workflowName}:${row.workflowVersion}"
}
