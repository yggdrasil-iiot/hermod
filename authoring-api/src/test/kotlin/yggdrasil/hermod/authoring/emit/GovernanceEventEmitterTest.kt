package yggdrasil.hermod.authoring.emit

import yggdrasil.hermod.opcua.OpcuaDbConnectionOverride
import yggdrasil.hermod.opcua.emit.GovernanceEvent
import yggdrasil.hermod.opcua.emit.GovernedNode
import yggdrasil.hermod.registry.GovernanceEventLedger
import yggdrasil.hermod.registry.RunStore
import yggdrasil.hermod.runtime.CompensationEvent
import yggdrasil.hermod.runtime.EnginePort
import yggdrasil.hermod.runtime.WorkflowInput
import yggdrasil.hermod.runtime.WorkflowOutput
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class GovernanceEventEmitterTest {

    // Pure unit test: point OpcuaDb at a dead port so any DB-backed default the emitter inherits fails
    // on every machine, instead of passing only while a local Postgres happens to be up.
    private var savedDbUrl: String? = null
    @BeforeEach fun noDb() { savedDbUrl = OpcuaDbConnectionOverride.url; OpcuaDbConnectionOverride.url = "jdbc:postgresql://127.0.0.1:1/none" }
    @AfterEach fun restoreDb() { OpcuaDbConnectionOverride.url = savedDbUrl }

    // ---- fakes ----

    /** In-memory [GovernanceEventLedger] (no DB): same slot rule (D6), gapless positions, same unpublished filter. */
    private class FakeLedger : GovernanceEventLedger({ error("no db in unit test") }) {
        val rows = mutableListOf<Stored>()
        val pending = linkedMapOf<String, Pending>()
        override fun append(slot: Slot, eventType: String, occurredAt: Long, render: (String, Long) -> String): Stored? {
            val terminal = isTerminal(eventType)
            if (has(slot.executionInstanceId, terminal)) { if (terminal) pending.remove(slot.executionInstanceId); return null }
            if (terminal) pending.remove(slot.executionInstanceId)
            val id = "evt-${rows.size + 1}"; val pos = rows.size + 1L
            return Stored(id, slot.scope, pos, slot.executionInstanceId, slot.runId, slot.runGeneration, eventType,
                if (terminal) 2 else 1, occurredAt, render(id, pos), null).also { rows += it }
        }
        override fun has(executionInstanceId: String, terminal: Boolean) =
            rows.any { it.executionInstanceId == executionInstanceId && isTerminal(it.eventType) == terminal }
        override fun markPublished(eventId: String, atMillis: Long) {
            val i = rows.indexOfFirst { it.eventId == eventId }; rows[i] = rows[i].copy(publishedAt = atMillis)
        }
        override fun unpublished(limit: Int) = rows
            .filter { it.publishedAt == null && !(it.eventType == "RECONCILING" && has(it.executionInstanceId, true)) }
            .sortedBy { it.position }.take(limit)
        override fun creationPending(limit: Int) = pending.values.take(limit)
        override fun creationFailed(executionInstanceId: String, error: String) {
            pending[executionInstanceId]?.let { pending[executionInstanceId] = it.copy(attempts = it.attempts + 1, lastError = error) }
        }
        override fun releasePending(executionInstanceId: String) { pending.remove(executionInstanceId) }
        /** What RunStore.markTerminal writes with the final status: nothing when the terminal event is already stored. */
        fun markPending(p: Pending) { if (!has(p.slot.executionInstanceId, true)) pending.putIfAbsent(p.slot.executionInstanceId, p) }
        fun stored(runId: String, type: String) = rows.single { it.runId == runId && it.eventType == type }
        fun published(runId: String, type: String) = rows.any { it.runId == runId && it.eventType == type && it.publishedAt != null }
        /** Test helper: a terminal event already stored for the run's instance. */
        fun claim(runId: String, type: String) = append(slotOf(runId), type, 1L) { _, _ -> "{}" }
    }

    /** Captures the GovernanceEvents the emitter hands to publishNdata; [online] false = broker unreachable. */
    private class CapturingSession(val events: MutableList<GovernanceEvent> = mutableListOf(), var online: Boolean = true) :
        SparkplugEdgeSession(FakeEdgeNodeTransport(), "Hermod", "Governance", { emptyList() }) {
        override fun publishNdata(ev: GovernanceEvent): Boolean { if (!online) return false; events += ev; return true }
    }

    private class ThrowingSession :
        SparkplugEdgeSession(FakeEdgeNodeTransport(), "Hermod", "Governance", { emptyList() }) {
        override fun publishNdata(ev: GovernanceEvent): Boolean = throw RuntimeException("boom")
    }

    private class FakePort(
        val status: String,
        val nodeStates: Map<String, String> = emptyMap(),
        val timeline: List<CompensationEvent> = emptyList(),
        var compFails: Boolean = false,
        val timelines: Map<String, List<CompensationEvent>> = emptyMap(),   // per execution instance, when given
    ) : EnginePort {
        val compQueries = mutableListOf<String>()
        override fun queryStatus(workflowId: String) = status
        override fun queryNodeStates(workflowId: String) = nodeStates
        override fun queryCompensationTimeline(workflowId: String) = timeline
        override fun queryCompensationTimeline(workflowId: String, executionInstanceId: String): List<CompensationEvent> {
            compQueries += executionInstanceId
            if (compFails) throw RuntimeException("comp ledger unreachable")
            return timelines[executionInstanceId] ?: timeline
        }
        override fun start(workflowId: String, input: WorkflowInput): String = nope()
        override fun signalApproval(workflowId: String) = nope()
        override fun signalReject(workflowId: String, reason: String) = nope()
        override fun signalRetry(workflowId: String, nodeId: String) = nope()
        override fun signalAbort(workflowId: String) = nope()
        override fun awaitResult(workflowId: String): WorkflowOutput = nope()
        private fun nope(): Nothing = throw UnsupportedOperationException()
    }

    private fun row(engine: String = "temporal", runId: String = "wf-1", instance: String? = "inst-$runId") =
        RunStore.Row(runId, "ot-recipe-stage-activate", "1", "{}", 0L, engine, executionInstanceId = instance)

    companion object {
        fun slotOf(runId: String) = GovernanceEventLedger.Slot("inst-$runId", "line-1", runId, 7L)
        val slotOfRow: (RunStore.Row) -> GovernanceEventLedger.Slot = { r ->
            GovernanceEventLedger.Slot(r.executionInstanceId ?: "legacy:${r.runId}", "line-1", r.runId, 7L)
        }
    }

    private val staged = listOf(GovernedNode("recipe.rpmSetpoint", 1400.0, "STAGED", "ns=2;s=Recipe/Rpm"))
    private fun audit(runId: String) =
        listOf(GovernedNode("recipe.rpmSetpoint", 1450.0, "CONFIRMED", "ns=2;s=Recipe/Rpm"))

    private fun noDefRef(runId: String): String? = null

    private fun emitter(session: SparkplugEdgeSession, log: GovernanceEventLedger, now: Long = 1000L) =
        GovernanceEventEmitter(session, log, slotOfRow, { staged }, ::audit, { now }, ::noDefRef)

    // ---- tests ----

    @Test fun `terminal COMPLETED emits CONFIRMED once then dedups`() {
        val s = CapturingSession(); val log = FakeLedger()
        val e = emitter(s, log)
        val port = FakePort("COMPLETED")
        e.observe("wf-1", row(), port)
        e.observe("wf-1", row(), port)   // second observe → deduped
        assertEquals(1, s.events.size)
        assertEquals("CONFIRMED", s.events[0].type)
        assertEquals(1450.0, s.events[0].nodes.first().value)   // enriched from audit summary
    }

    @Test fun `in-flight non-terminal emits RECONCILING with STAGED nodes`() {
        val s = CapturingSession(); val log = FakeLedger()
        // stage DONE + activate still RUNNING = reconciliation underway (field staged, not yet terminal)
        emitter(s, log).observe("wf-1", row(), FakePort("RUNNING", mapOf("stage" to "DONE", "activate" to "RUNNING")))
        assertEquals(1, s.events.size)
        assertEquals("RECONCILING", s.events[0].type)
        assertEquals("STAGED", s.events[0].nodes.first().outcome)
        assertEquals("IN_FLIGHT", s.events[0].status)
    }

    @Test fun `a run parked at the human gate (AWAITING_APPROVAL) is still in-flight and emits RECONCILING`() {
        val s = CapturingSession(); val log = FakeLedger()
        // B1: the gate node is the last non-terminal node in AWAITING_APPROVAL — must count as in-flight so
        // RECONCILING is not suppressed for the whole (human-paced) parked window.
        emitter(s, log).observe("wf-1", row(), FakePort("RUNNING", mapOf("stage" to "DONE", "activate" to "AWAITING_APPROVAL")))
        assertEquals(1, s.events.size)
        assertEquals("RECONCILING", s.events[0].type)
    }

    @Test fun `not-yet-staged run (no node DONE) does not emit RECONCILING`() {
        val s = CapturingSession(); val log = FakeLedger()
        // nothing finished yet → not "in-flight" → no premature RECONCILING
        emitter(s, log).observe("wf-1", row(), FakePort("RUNNING", mapOf("stage" to "RUNNING", "activate" to "PENDING")))
        assertTrue(s.events.isEmpty())
    }

    @Test fun `ordering guard - RECONCILING not emitted once a terminal was claimed`() {
        val s = CapturingSession(); val log = FakeLedger()
        // terminal already emitted for this run
        log.claim("wf-1", "CONFIRMED")
        emitter(s, log).observe("wf-1", row(), FakePort("RUNNING", mapOf("stage" to "DONE", "activate" to "RUNNING")))
        assertTrue(s.events.isEmpty())   // no out-of-order RECONCILING after terminal
    }

    @Test fun `terminal falls back to canonical setpoints when run-keyed audit is empty`() {
        val s = CapturingSession(); val log = FakeLedger()
        // summarize returns empty (R1 audit not run-keyed) -> emitter uses staged canonical nodes,
        // re-tagged with the terminal outcome so the event still carries the governed node key.
        val e = GovernanceEventEmitter(s, log, slotOfRow, { staged }, { emptyList() }, { 1000L }, ::noDefRef)
        e.observe("wf-1", row(), FakePort("COMPLETED"))
        val node = s.events.single().nodes.single()
        assertEquals("recipe.rpmSetpoint", node.logicalKey)   // twin can correlate the finding
        assertEquals("CONFIRMED", node.outcome)               // outcome mapped from CONFIRMED event
        assertEquals(1400.0, node.value)                      // canonical desired value
    }

    @Test fun `compensated terminal emits RECON_FAILED`() {
        val s = CapturingSession(); val log = FakeLedger()
        val comp = listOf(CompensationEvent(0, "stage", "opcua.write", "1", "RESTORED", 5L))
        emitter(s, log).observe("wf-1", row(), FakePort("COMPLETED", timeline = comp))
        assertEquals("RECON_FAILED", s.events.single().type)
        assertEquals("COMPENSATED", s.events.single().compOutcome)
    }

    @Test fun `failed terminal status emits RECON_FAILED`() {
        val s = CapturingSession(); val log = FakeLedger()
        emitter(s, log).observe("wf-1", row(), FakePort("FAILED"))
        assertEquals("RECON_FAILED", s.events.single().type)
    }

    @Test fun `events carry the run's version reference from the provenance lookup`() {
        val s = CapturingSession(); val log = FakeLedger()
        val sha = "d".repeat(40)
        val e = GovernanceEventEmitter(s, log, slotOfRow, { staged }, ::audit, { 1000L }, { runId -> if (runId == "wf-1") sha else null })
        e.observe("wf-1", row(), FakePort("RUNNING", mapOf("stage" to "DONE", "activate" to "RUNNING")))
        e.observe("wf-1", row(), FakePort("COMPLETED"))
        assertEquals(listOf("RECONCILING", "CONFIRMED"), s.events.map { it.type })
        assertEquals(listOf(sha, sha), s.events.map { it.defRef })
    }

    @Test fun `publish throwing does not escape observe (fail-open)`() {
        val log = FakeLedger()
        val e = GovernanceEventEmitter(ThrowingSession(), log, slotOfRow, { staged }, ::audit, { 1L }, ::noDefRef)
        assertDoesNotThrow { e.observe("wf-1", row(), FakePort("COMPLETED")) }
    }

    // defRef is optional enrichment (nullable on GovernanceEvent and on the wire), and it is looked up after the
    // write-once claim: a failed lookup must drop the defRef, not the event, or later observes dedup it forever.
    private fun provenanceDown(runId: String): String? =
        throw java.sql.SQLException("relation \"reconciliation_provenance\" does not exist")

    @Test fun `provenance lookup failure still publishes RECONCILING without defRef`() {
        val s = CapturingSession(); val log = FakeLedger()
        val e = GovernanceEventEmitter(s, log, slotOfRow, { staged }, ::audit, { 1000L }, ::provenanceDown)
        e.observe("wf-1", row(), FakePort("RUNNING", mapOf("stage" to "DONE", "activate" to "RUNNING")))
        val ev = s.events.single()
        assertEquals("RECONCILING", ev.type)
        assertNull(ev.defRef)
    }

    @Test fun `provenance lookup failure still publishes the terminal event without defRef`() {
        val s = CapturingSession(); val log = FakeLedger()
        val e = GovernanceEventEmitter(s, log, slotOfRow, { staged }, ::audit, { 1000L }, ::provenanceDown)
        e.observe("wf-1", row(), FakePort("COMPLETED"))
        val ev = s.events.single()
        assertEquals("CONFIRMED", ev.type)
        assertEquals(1450.0, ev.nodes.first().value)   // audit enrichment unaffected
        assertNull(ev.defRef)
    }

    // ---- redelivery: a claim is not a publish ----

    @Test fun `an event decided while the broker is unreachable is sent by the next flush with its own timestamp`() {
        val s = CapturingSession(online = false); val log = FakeLedger()
        var clock = 1000L
        val e = GovernanceEventEmitter(s, log, slotOfRow, { staged }, ::audit, { clock }, ::noDefRef)
        e.observe("wf-1", row(), FakePort("COMPLETED"))
        e.observe("wf-1", row(), FakePort("COMPLETED"))       // a later observe does not re-decide it
        assertTrue(s.events.isEmpty()); assertFalse(log.published("wf-1", "CONFIRMED"))
        clock = 5000L; s.online = true
        e.flushPending()
        val ev = s.events.single()
        assertEquals("CONFIRMED", ev.type)
        assertEquals(1000L, ev.atMillis)                          // the decision time, not the resend time
        assertEquals(1450.0, ev.nodes.single().value)
        assertTrue(log.published("wf-1", "CONFIRMED"))
        e.flushPending()
        assertEquals(1, s.events.size)                            // sent once
    }

    @Test fun `an event sent on the first try is not sent again by a flush`() {
        val s = CapturingSession(); val log = FakeLedger()
        val e = emitter(s, log)
        e.observe("wf-1", row(), FakePort("COMPLETED"))
        e.flushPending()
        assertEquals(1, s.events.size)
        assertTrue(log.published("wf-1", "CONFIRMED"))
    }

    @Test fun `a flush sends pending events oldest first`() {
        val s = CapturingSession(online = false); val log = FakeLedger()
        var clock = 1000L
        val e = GovernanceEventEmitter(s, log, slotOfRow, { staged }, ::audit, { clock }, ::noDefRef)
        e.observe("wf-a", row(runId = "wf-a"), FakePort("COMPLETED"))
        clock = 2000L
        e.observe("wf-b", row(runId = "wf-b"), FakePort("FAILED"))
        s.online = true
        e.flushPending()
        assertEquals(listOf("wf-a" to 1000L, "wf-b" to 2000L), s.events.map { it.runId to it.atMillis })
    }

    @Test fun `a RECONCILING left unsent is dropped once the run reached a terminal`() {
        val s = CapturingSession(online = false); val log = FakeLedger()
        val e = emitter(s, log)
        e.observe("wf-1", row(), FakePort("RUNNING", mapOf("stage" to "DONE", "activate" to "RUNNING")))
        e.observe("wf-1", row(), FakePort("COMPLETED"))
        s.online = true
        e.flushPending()
        assertEquals(listOf("CONFIRMED"), s.events.map { it.type })   // no stale in-flight state after the outcome
    }

    @Test fun `a flush that fails is fail-open`() {
        val log = FakeLedger()
        GovernanceEventEmitter(CapturingSession(online = false), log, slotOfRow, { staged }, ::audit, { 1L }, ::noDefRef)
            .observe("wf-1", row(), FakePort("COMPLETED"))
        val e = GovernanceEventEmitter(ThrowingSession(), log, slotOfRow, { staged }, ::audit, { 1L }, ::noDefRef)
        assertDoesNotThrow { e.flushPending() }
        assertFalse(log.published("wf-1", "CONFIRMED"))
    }

    // ---- R01: events belong to an execution instance (D6, D8) ----

    @Test fun `stored events carry the ledger's id, position, instance, generation and schemaVersion 2`() {
        val s = CapturingSession(); val log = FakeLedger()
        val e = emitter(s, log)
        e.observe("wf-1", row(), FakePort("RUNNING", mapOf("stage" to "DONE", "activate" to "RUNNING")))
        e.observe("wf-1", row(), FakePort("COMPLETED"))
        val (rec, conf) = s.events
        assertEquals(listOf(1L, 2L), listOf(rec.position, conf.position))
        assertEquals(listOf(1, 2), listOf(rec.eventSequence, conf.eventSequence))
        assertEquals(listOf("evt-1", "evt-2"), listOf(rec.eventId, conf.eventId))
        for (ev in s.events) {
            assertEquals(2, ev.schemaVersion); assertEquals("line-1", ev.stream)
            assertEquals("inst-wf-1", ev.executionInstanceId); assertEquals(7L, ev.runGeneration)
        }
    }

    @Test fun `a resend keeps the eventId and position it was stored with`() {
        val s = CapturingSession(online = false); val log = FakeLedger()
        val e = emitter(s, log)
        e.observe("wf-1", row(), FakePort("COMPLETED"))
        s.online = true
        e.flushPending()
        val stored = log.stored("wf-1", "CONFIRMED")
        assertEquals(stored.eventId, s.events.single().eventId)
        assertEquals(stored.position, s.events.single().position)
    }

    @Test fun `a full re-run under the same runId is a new instance and gets its own terminal event`() {
        val s = CapturingSession(); val log = FakeLedger()
        val e = emitter(s, log)
        val comp = listOf(CompensationEvent(0, "stage", "opcua.write", "1", "RESTORED", 5L))
        e.observe("wf-1", row(instance = "inst-a"), FakePort("COMPLETED", timeline = comp))
        e.observe("wf-1", row(instance = "inst-b"), FakePort("COMPLETED"))
        e.observe("wf-1", row(instance = "inst-a"), FakePort("COMPLETED"))     // A observed again: nothing new
        assertEquals(listOf("RECON_FAILED" to "inst-a", "CONFIRMED" to "inst-b"), s.events.map { it.type to it.executionInstanceId })
        assertEquals(listOf("COMPENSATED", "NONE"), s.events.map { it.compOutcome })
    }

    @Test fun `a terminal of the other kind is never stored for an instance that already has one`() {
        val s = CapturingSession(); val log = FakeLedger()
        val e = emitter(s, log)
        e.observe("wf-1", row(), FakePort("FAILED"))
        e.observe("wf-1", row(), FakePort("COMPLETED"))
        assertEquals(listOf("RECON_FAILED"), s.events.map { it.type })
    }

    @Test fun `a run started before R01 uses its legacy instance id`() {
        val s = CapturingSession(); val log = FakeLedger()
        emitter(s, log).observe("wf-1", row(instance = null), FakePort("COMPLETED"))
        assertEquals("legacy:wf-1", s.events.single().executionInstanceId)
    }

    // ---- H2 item 7 and 9: event-creation pending ----

    private val compensated = listOf(CompensationEvent(0, "stage", "opcua.write", "1", "COMPENSATED", 5L))

    @Test fun `a failed compensation query stores nothing and keeps the execution pending, and never decides NONE`() {
        val s = CapturingSession(); val log = FakeLedger(); val e = emitter(s, log)
        val port = FakePort("FAILED", compFails = true)
        e.observe("wf-1", row(), port)                                   // first sight: the query fails
        log.markPending(e.pendingFor(row(), "FAILED"))                   // what markTerminal writes in the same tx
        repeat(3) { e.drainCreationPending({ port }) }                    // run frozen or not: the sweep keeps trying
        assertTrue(log.rows.isEmpty())
        assertTrue(s.events.isEmpty())
        assertEquals(3, log.pending.getValue("inst-wf-1").attempts)
        port.compFails = false                                            // the ledger is reachable again
        e.drainCreationPending({ FakePort("FAILED", timeline = compensated) })
        assertEquals(listOf("RECON_FAILED"), s.events.map { it.type })
        assertEquals("COMPENSATED", s.events[0].compOutcome)
        assertTrue(log.pending.isEmpty())                                 // stored and released together
    }

    @Test fun `an empty timeline that was read is NONE, and the terminal event is created from the pending row alone`() {
        val s = CapturingSession(); val log = FakeLedger(); val e = emitter(s, log)
        log.markPending(e.pendingFor(row(), "COMPLETED"))
        e.drainCreationPending({ FakePort("RUNNING") })                   // the status comes from the row, not the engine now
        assertEquals("CONFIRMED", s.events.single().type)
        assertEquals("NONE", s.events[0].compOutcome)
        assertEquals("COMPLETED", s.events[0].status)
        assertEquals("ot-recipe-stage-activate:1", s.events[0].workflow)
        assertEquals("inst-wf-1", s.events[0].executionInstanceId)
    }

    @Test fun `the compensation timeline is read for the pinned execution, not the run's current one`() {
        val s = CapturingSession(); val log = FakeLedger(); val e = emitter(s, log)
        val a = row(instance = "inst-A"); val b = row(instance = "inst-B")
        log.markPending(e.pendingFor(a, "FAILED"))                        // A ended compensated; B re-ran clean since
        val port = FakePort("COMPLETED", timelines = mapOf("inst-A" to compensated, "inst-B" to emptyList()))
        e.observe("wf-1", b, port)                                        // B's terminal, decided live
        e.drainCreationPending({ port })                                  // A's terminal, from its pending row
        assertEquals(listOf("inst-B", "inst-A"), port.compQueries)
        val byInstance = s.events.associateBy { it.executionInstanceId }
        assertEquals("CONFIRMED" to "NONE", byInstance.getValue("inst-B").let { it.type to it.compOutcome })
        assertEquals("RECON_FAILED" to "COMPENSATED", byInstance.getValue("inst-A").let { it.type to it.compOutcome })
    }

    @Test fun `a pending execution whose terminal event is already stored is released without a second event`() {
        val s = CapturingSession(); val log = FakeLedger(); val e = emitter(s, log)
        log.claim("wf-1", "CONFIRMED")
        log.pending["inst-wf-1"] = e.pendingFor(row(), "COMPLETED")       // a row left by a crash between the two
        e.drainCreationPending({ FakePort("COMPLETED") })
        assertTrue(log.pending.isEmpty())
        assertTrue(s.events.isEmpty())
        assertEquals(1, log.rows.size)
    }
}
