package yggdrasil.hermod.authoring.emit

import yggdrasil.hermod.opcua.OpcuaDbConnectionOverride
import yggdrasil.hermod.opcua.emit.GovernanceEvent
import yggdrasil.hermod.opcua.emit.GovernedNode
import yggdrasil.hermod.registry.EmittedEventStore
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

    /** In-memory write-once claim set (no DB). Mirrors [EmittedEventStore.unpublished]'s filter. */
    private class FakeEmittedLog : EmittedEventStore({ error("no db in unit test") }) {
        private class Claim(val at: Long, val json: String?, var publishedAt: Long? = null)
        private val claims = LinkedHashMap<Pair<String, String>, Claim>()
        override fun tryClaim(runId: String, eventType: String, atMillis: Long, eventJson: String?): Boolean =
            if ((runId to eventType) in claims) false else { claims[runId to eventType] = Claim(atMillis, eventJson); true }
        override fun claimed(runId: String, eventType: String): Boolean =
            (runId to eventType) in claims
        override fun markPublished(runId: String, eventType: String, atMillis: Long) {
            claims[runId to eventType]?.publishedAt = atMillis
        }
        override fun unpublished(limit: Int): List<Pending> = claims.entries
            .filter { (k, c) -> c.publishedAt == null && c.json != null &&
                !(k.second == "RECONCILING" && (claimed(k.first, "CONFIRMED") || claimed(k.first, "RECON_FAILED"))) }
            .sortedBy { it.value.at }.take(limit)
            .map { (k, c) -> Pending(k.first, k.second, c.json!!) }
        fun published(runId: String, eventType: String) = claims[runId to eventType]?.publishedAt != null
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
    ) : EnginePort {
        override fun queryStatus(workflowId: String) = status
        override fun queryNodeStates(workflowId: String) = nodeStates
        override fun queryCompensationTimeline(workflowId: String) = timeline
        override fun start(workflowId: String, input: WorkflowInput): String = nope()
        override fun signalApproval(workflowId: String) = nope()
        override fun signalReject(workflowId: String, reason: String) = nope()
        override fun signalRetry(workflowId: String, nodeId: String) = nope()
        override fun signalAbort(workflowId: String) = nope()
        override fun awaitResult(workflowId: String): WorkflowOutput = nope()
        private fun nope(): Nothing = throw UnsupportedOperationException()
    }

    private fun row(engine: String = "temporal") =
        RunStore.Row("wf-1", "ot-recipe-stage-activate", "1", "{}", 0L, engine)

    private val staged = listOf(GovernedNode("recipe.rpmSetpoint", 1400.0, "STAGED", "ns=2;s=Recipe/Rpm"))
    private fun audit(runId: String) =
        listOf(GovernedNode("recipe.rpmSetpoint", 1450.0, "CONFIRMED", "ns=2;s=Recipe/Rpm"))

    private fun noDefRef(runId: String): String? = null

    private fun emitter(session: SparkplugEdgeSession, log: EmittedEventStore, now: Long = 1000L) =
        GovernanceEventEmitter(session, log, { staged }, ::audit, { now }, ::noDefRef)

    // ---- tests ----

    @Test fun `terminal COMPLETED emits CONFIRMED once then dedups`() {
        val s = CapturingSession(); val log = FakeEmittedLog()
        val e = emitter(s, log)
        val port = FakePort("COMPLETED")
        e.observe("wf-1", row(), port)
        e.observe("wf-1", row(), port)   // second observe → deduped
        assertEquals(1, s.events.size)
        assertEquals("CONFIRMED", s.events[0].type)
        assertEquals(1450.0, s.events[0].nodes.first().value)   // enriched from audit summary
    }

    @Test fun `in-flight non-terminal emits RECONCILING with STAGED nodes`() {
        val s = CapturingSession(); val log = FakeEmittedLog()
        // stage DONE + activate still RUNNING = reconciliation underway (field staged, not yet terminal)
        emitter(s, log).observe("wf-1", row(), FakePort("RUNNING", mapOf("stage" to "DONE", "activate" to "RUNNING")))
        assertEquals(1, s.events.size)
        assertEquals("RECONCILING", s.events[0].type)
        assertEquals("STAGED", s.events[0].nodes.first().outcome)
        assertEquals("IN_FLIGHT", s.events[0].status)
    }

    @Test fun `a run parked at the human gate (AWAITING_APPROVAL) is still in-flight and emits RECONCILING`() {
        val s = CapturingSession(); val log = FakeEmittedLog()
        // B1: the gate node is the last non-terminal node in AWAITING_APPROVAL — must count as in-flight so
        // RECONCILING is not suppressed for the whole (human-paced) parked window.
        emitter(s, log).observe("wf-1", row(), FakePort("RUNNING", mapOf("stage" to "DONE", "activate" to "AWAITING_APPROVAL")))
        assertEquals(1, s.events.size)
        assertEquals("RECONCILING", s.events[0].type)
    }

    @Test fun `not-yet-staged run (no node DONE) does not emit RECONCILING`() {
        val s = CapturingSession(); val log = FakeEmittedLog()
        // nothing finished yet → not "in-flight" → no premature RECONCILING
        emitter(s, log).observe("wf-1", row(), FakePort("RUNNING", mapOf("stage" to "RUNNING", "activate" to "PENDING")))
        assertTrue(s.events.isEmpty())
    }

    @Test fun `ordering guard - RECONCILING not emitted once a terminal was claimed`() {
        val s = CapturingSession(); val log = FakeEmittedLog()
        // terminal already emitted for this run
        log.tryClaim("wf-1", "CONFIRMED", 1L)
        emitter(s, log).observe("wf-1", row(), FakePort("RUNNING", mapOf("stage" to "DONE", "activate" to "RUNNING")))
        assertTrue(s.events.isEmpty())   // no out-of-order RECONCILING after terminal
    }

    @Test fun `terminal falls back to canonical setpoints when run-keyed audit is empty`() {
        val s = CapturingSession(); val log = FakeEmittedLog()
        // summarize returns empty (R1 audit not run-keyed) -> emitter uses staged canonical nodes,
        // re-tagged with the terminal outcome so the event still carries the governed node key.
        val e = GovernanceEventEmitter(s, log, { staged }, { emptyList() }, { 1000L }, ::noDefRef)
        e.observe("wf-1", row(), FakePort("COMPLETED"))
        val node = s.events.single().nodes.single()
        assertEquals("recipe.rpmSetpoint", node.logicalKey)   // twin can correlate the finding
        assertEquals("CONFIRMED", node.outcome)               // outcome mapped from CONFIRMED event
        assertEquals(1400.0, node.value)                      // canonical desired value
    }

    @Test fun `compensated terminal emits RECON_FAILED`() {
        val s = CapturingSession(); val log = FakeEmittedLog()
        val comp = listOf(CompensationEvent(0, "stage", "opcua.write", "1", "RESTORED", 5L))
        emitter(s, log).observe("wf-1", row(), FakePort("COMPLETED", timeline = comp))
        assertEquals("RECON_FAILED", s.events.single().type)
        assertEquals("COMPENSATED", s.events.single().compOutcome)
    }

    @Test fun `failed terminal status emits RECON_FAILED`() {
        val s = CapturingSession(); val log = FakeEmittedLog()
        emitter(s, log).observe("wf-1", row(), FakePort("FAILED"))
        assertEquals("RECON_FAILED", s.events.single().type)
    }

    @Test fun `events carry the run's version reference from the provenance lookup`() {
        val s = CapturingSession(); val log = FakeEmittedLog()
        val sha = "d".repeat(40)
        val e = GovernanceEventEmitter(s, log, { staged }, ::audit, { 1000L }, { runId -> if (runId == "wf-1") sha else null })
        e.observe("wf-1", row(), FakePort("RUNNING", mapOf("stage" to "DONE", "activate" to "RUNNING")))
        e.observe("wf-1", row(), FakePort("COMPLETED"))
        assertEquals(listOf("RECONCILING", "CONFIRMED"), s.events.map { it.type })
        assertEquals(listOf(sha, sha), s.events.map { it.defRef })
    }

    @Test fun `publish throwing does not escape observe (fail-open)`() {
        val log = FakeEmittedLog()
        val e = GovernanceEventEmitter(ThrowingSession(), log, { staged }, ::audit, { 1L }, ::noDefRef)
        assertDoesNotThrow { e.observe("wf-1", row(), FakePort("COMPLETED")) }
    }

    // defRef is optional enrichment (nullable on GovernanceEvent and on the wire), and it is looked up after the
    // write-once claim: a failed lookup must drop the defRef, not the event, or later observes dedup it forever.
    private fun provenanceDown(runId: String): String? =
        throw java.sql.SQLException("relation \"reconciliation_provenance\" does not exist")

    @Test fun `provenance lookup failure still publishes RECONCILING without defRef`() {
        val s = CapturingSession(); val log = FakeEmittedLog()
        val e = GovernanceEventEmitter(s, log, { staged }, ::audit, { 1000L }, ::provenanceDown)
        e.observe("wf-1", row(), FakePort("RUNNING", mapOf("stage" to "DONE", "activate" to "RUNNING")))
        val ev = s.events.single()
        assertEquals("RECONCILING", ev.type)
        assertNull(ev.defRef)
    }

    @Test fun `provenance lookup failure still publishes the terminal event without defRef`() {
        val s = CapturingSession(); val log = FakeEmittedLog()
        val e = GovernanceEventEmitter(s, log, { staged }, ::audit, { 1000L }, ::provenanceDown)
        e.observe("wf-1", row(), FakePort("COMPLETED"))
        val ev = s.events.single()
        assertEquals("CONFIRMED", ev.type)
        assertEquals(1450.0, ev.nodes.first().value)   // audit enrichment unaffected
        assertNull(ev.defRef)
    }

    // ---- redelivery: a claim is not a publish ----

    @Test fun `an event decided while the broker is unreachable is sent by the next flush with its own timestamp`() {
        val s = CapturingSession(online = false); val log = FakeEmittedLog()
        var clock = 1000L
        val e = GovernanceEventEmitter(s, log, { staged }, ::audit, { clock }, ::noDefRef)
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
        val s = CapturingSession(); val log = FakeEmittedLog()
        val e = emitter(s, log)
        e.observe("wf-1", row(), FakePort("COMPLETED"))
        e.flushPending()
        assertEquals(1, s.events.size)
        assertTrue(log.published("wf-1", "CONFIRMED"))
    }

    @Test fun `a flush sends pending events oldest first`() {
        val s = CapturingSession(online = false); val log = FakeEmittedLog()
        var clock = 1000L
        val e = GovernanceEventEmitter(s, log, { staged }, ::audit, { clock }, ::noDefRef)
        e.observe("wf-a", row(), FakePort("COMPLETED"))
        clock = 2000L
        e.observe("wf-b", row(), FakePort("FAILED"))
        s.online = true
        e.flushPending()
        assertEquals(listOf("wf-a" to 1000L, "wf-b" to 2000L), s.events.map { it.runId to it.atMillis })
    }

    @Test fun `a RECONCILING left unsent is dropped once the run reached a terminal`() {
        val s = CapturingSession(online = false); val log = FakeEmittedLog()
        val e = emitter(s, log)
        e.observe("wf-1", row(), FakePort("RUNNING", mapOf("stage" to "DONE", "activate" to "RUNNING")))
        e.observe("wf-1", row(), FakePort("COMPLETED"))
        s.online = true
        e.flushPending()
        assertEquals(listOf("CONFIRMED"), s.events.map { it.type })   // no stale in-flight state after the outcome
    }

    @Test fun `a flush that fails is fail-open`() {
        val log = FakeEmittedLog()
        GovernanceEventEmitter(CapturingSession(online = false), log, { staged }, ::audit, { 1L }, ::noDefRef)
            .observe("wf-1", row(), FakePort("COMPLETED"))
        val e = GovernanceEventEmitter(ThrowingSession(), log, { staged }, ::audit, { 1L }, ::noDefRef)
        assertDoesNotThrow { e.flushPending() }
        assertFalse(log.published("wf-1", "CONFIRMED"))
    }
}
