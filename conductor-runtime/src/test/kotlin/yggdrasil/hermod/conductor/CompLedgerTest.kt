package yggdrasil.hermod.conductor

import yggdrasil.hermod.blocks.Db
import org.junit.jupiter.api.BeforeAll
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@Testcontainers
class CompLedgerTest {

    companion object {
        @Container
        @JvmField
        val postgres = PostgreSQLContainer<Nothing>("postgres:16").apply {
            withDatabaseName("hermod_test")
            withUsername("hermod")
            withPassword("hermod")
        }

        @BeforeAll
        @JvmStatic
        fun setup() {
            DbTestSupport.override(postgres.jdbcUrl, postgres.username, postgres.password)
            CompLedger { Db.connect() }.migrate()   // creates the R01 table on an empty database
        }
    }

    private val ledger = CompLedger { Db.connect() }

    @Test
    fun `append then read-for-compensation by nodeId returns the row and marks compensated`() {
        val ei = "ei-ledger-1"
        ledger.append(ei, "wf-ledger-1", "n0", "db.read", "1.0.0", mapOf("k" to "v1"))
        ledger.append(ei, "wf-ledger-1", "n1", "db.upsert", "1.2.0", mapOf("insertedIds" to "[\"a\"]"))
        val toComp = ledger.readForCompensation(ei, "n1")
        assertEquals("db.upsert", toComp!!.blockId)
        assertEquals(mapOf("insertedIds" to "[\"a\"]"), toComp.boundState)
        ledger.recordResult(ei, "n1", "COMPENSATED", 1000L)
        assertNull(ledger.readForCompensation(ei, "n1"))
    }

    @Test
    fun `two nodes with the SAME blockId compensate independently (conc-comp)`() {
        val ei = "ei-same-block"
        ledger.append(ei, "wf-same-block", "b", "db.upsert", "1.2.0", mapOf("insertedIds" to "[\"r1\"]"))
        ledger.append(ei, "wf-same-block", "c", "db.upsert", "1.2.0", mapOf("insertedIds" to "[\"r2\"]"))
        assertEquals(mapOf("insertedIds" to "[\"r1\"]"), ledger.readForCompensation(ei, "b")!!.boundState)
        assertEquals(mapOf("insertedIds" to "[\"r2\"]"), ledger.readForCompensation(ei, "c")!!.boundState)
        ledger.recordResult(ei, "b", "COMPENSATED", 1000L)
        assertNull(ledger.readForCompensation(ei, "b"))
        assertEquals(mapOf("insertedIds" to "[\"r2\"]"), ledger.readForCompensation(ei, "c")!!.boundState)
    }

    @Test
    fun `a fault is armed only for its own key and phase, and an absent fault_inject table means none`() {
        Db.connect().use { c -> c.createStatement().use { it.execute("DROP TABLE IF EXISTS fault_inject") } }
        assertEquals(false, ledger.isFaultArmed("ei-x", "comp-query"))
        Db.connect().use { c -> c.createStatement().use {
            it.execute("CREATE TABLE fault_inject (block_id text NOT NULL, phase text NOT NULL DEFAULT 'forward', PRIMARY KEY (block_id, phase))")
            it.execute("INSERT INTO fault_inject VALUES ('ei-x', 'comp-query'), ('db.upsert', 'compensate')")
        } }
        try {
            assertEquals(true, ledger.isFaultArmed("ei-x", "comp-query"))
            assertEquals(false, ledger.isFaultArmed("ei-y", "comp-query"))
            assertEquals(false, ledger.isFaultArmed("ei-x", "rerun-id"))
            assertEquals(true, ledger.isCompensateFaultArmed("db.upsert"))
            assertEquals(false, ledger.isCompensateFaultArmed("ei-x"))
        } finally {
            Db.connect().use { c -> c.createStatement().use { it.execute("DROP TABLE fault_inject") } }
        }
    }

    @Test
    fun `read-for-compensation returns null for unknown node`() {
        assertNull(ledger.readForCompensation("ei-none", "nX"))
    }

    @Test
    fun `append is idempotent on (execution_instance_id, node_id)`() {
        val ei = "ei-idem"
        ledger.append(ei, "wf-idem", "n0", "db.upsert", "1.2.0", mapOf("insertedIds" to "[\"a\"]"))
        ledger.append(ei, "wf-idem", "n0", "db.upsert", "1.2.0", mapOf("insertedIds" to "[\"b\"]"))
        assertEquals(mapOf("insertedIds" to "[\"a\"]"), ledger.readForCompensation(ei, "n0")!!.boundState)
    }

    @Test
    fun `recordResult assigns monotonic idx and readTimeline returns ordered events`() {
        val ei = "ei-timeline-1"
        ledger.append(ei, "wf-timeline-1", "interlockAck", "notify.email", "1.0.0", mapOf("k" to "v"))
        ledger.append(ei, "wf-timeline-1", "recordPlan", "db.upsert", "1.2.0", mapOf("insertedIds" to "[\"a\"]"))
        ledger.recordResult(ei, "interlockAck", "COMPENSATED", 1000L)   // reverse-topo: first
        ledger.recordResult(ei, "recordPlan", "COMPENSATED", 2000L)     // second
        val t = ledger.readTimeline(ei)
        assertEquals(2, t.size)
        assertEquals(listOf(0, 1), t.map { it.index })
        assertEquals(listOf("interlockAck", "recordPlan"), t.map { it.nodeId })
        assertEquals(listOf("notify.email", "db.upsert"), t.map { it.blockId })
        assertEquals(listOf("COMPENSATED", "COMPENSATED"), t.map { it.outcome })
        assertEquals(listOf(1000L, 2000L), t.map { it.atMillis })
    }

    @Test
    fun `readTimeline records a FAILED outcome and excludes uncompensated rows`() {
        val ei = "ei-timeline-2"
        ledger.append(ei, "wf-timeline-2", "a", "notify.email", "1.0.0", mapOf("k" to "v"))
        ledger.append(ei, "wf-timeline-2", "b", "db.upsert", "1.2.0", mapOf("k" to "v"))   // never compensated
        ledger.recordResult(ei, "a", "FAILED", 5000L)
        val t = ledger.readTimeline(ei)
        assertEquals(1, t.size)
        assertEquals("a", t[0].nodeId); assertEquals("FAILED", t[0].outcome); assertEquals(0, t[0].index)
    }

    @Test
    fun `readTimeline is empty for a run with no compensations`() {
        assertEquals(emptyList(), ledger.readTimeline("ei-none-timeline"))
    }

    // R01 D10 regression (replaces the clearForWorkflow test): a full re-run keeps the workflowId and nodeIds but is
    // a new execution. A's compensated rows stay, B's rows are written next to them, and neither sees the other.
    @Test
    fun `two executions of the same workflowId and nodeId keep separate rows`() {
        val wf = "wf-rerun"; val a = "ei-A"; val b = "ei-B"
        ledger.append(a, wf, "interlockAck", "notify.email", "1.0.0", mapOf("run" to "A"))
        ledger.append(a, wf, "recordPlan", "db.upsert", "1.2.0", mapOf("run" to "A"))
        ledger.recordResult(a, "interlockAck", "COMPENSATED", 1000L)
        ledger.recordResult(a, "recordPlan", "COMPENSATED", 2000L)

        // Before R01 this insert hit ON CONFLICT (workflow_id, node_id) DO NOTHING and B's row was lost.
        ledger.append(b, wf, "interlockAck", "notify.email", "1.0.0", mapOf("run" to "B"))
        ledger.append(b, wf, "recordPlan", "db.upsert", "1.2.0", mapOf("run" to "B"))

        assertEquals(mapOf("run" to "B"), ledger.readForCompensation(b, "recordPlan")!!.boundState)
        assertEquals(emptyList(), ledger.readTimeline(b))                       // B has compensated nothing
        assertEquals(listOf("interlockAck", "recordPlan"), ledger.readTimeline(a).map { it.nodeId })   // A intact
        assertNull(ledger.readForCompensation(a, "recordPlan"))                  // A stays compensated

        ledger.recordResult(b, "recordPlan", "COMPENSATED", 3000L)
        assertEquals(listOf(0), ledger.readTimeline(b).map { it.index })         // B's idx counts from 0
        assertEquals(listOf(0, 1), ledger.readTimeline(a).map { it.index })      // A unchanged
        assertEquals(4, DbTestSupport.count("comp_ledger", "workflow_id = '$wf'"))
    }

    // R01 D9: a database that holds pre-R01 rows keeps them; they move under the legacy id, out of new executions.
    @Test
    fun `migrate keeps pre-R01 rows under the legacy id and is idempotent`() {
        DbTestSupport.exec("CREATE SCHEMA IF NOT EXISTS legacy_mig")
        val legacy = CompLedger {
            Db.connect().also { it.createStatement().use { s -> s.execute("SET search_path TO legacy_mig") } }
        }
        DbTestSupport.exec("""
            CREATE TABLE legacy_mig.comp_ledger (
              workflow_id text NOT NULL, node_id text NOT NULL, block_id text NOT NULL, version text NOT NULL,
              bound_state jsonb NOT NULL, compensated boolean NOT NULL DEFAULT false, outcome text,
              at_millis bigint, idx int, PRIMARY KEY (workflow_id, node_id))
        """.trimIndent())
        DbTestSupport.exec("""
            INSERT INTO legacy_mig.comp_ledger(workflow_id, node_id, block_id, version, bound_state, compensated, outcome, at_millis, idx)
            VALUES ('wf-old', 'n1', 'db.upsert', '1.2.0', '{"k":"v"}', true, 'COMPENSATED', 10, 0),
                   ('wf-old', 'n2', 'db.upsert', '1.2.0', '{"k":"w"}', false, NULL, NULL, NULL)
        """.trimIndent())

        legacy.migrate()
        legacy.migrate()   // idempotent

        val id = CompLedger.legacyInstanceId("wf-old")
        assertEquals(listOf("n1"), legacy.readTimeline(id).map { it.nodeId })
        assertNotNull(legacy.readForCompensation(id, "n2"))
        // A new execution under the same workflowId does not see the legacy rows.
        legacy.append("ei-new", "wf-old", "n2", "db.upsert", "1.2.0", mapOf("k" to "new"))
        assertEquals(mapOf("k" to "new"), legacy.readForCompensation("ei-new", "n2")!!.boundState)
        assertEquals(mapOf("k" to "w"), legacy.readForCompensation(id, "n2")!!.boundState)
        assertEquals(3, DbTestSupport.count("legacy_mig.comp_ledger"))
    }
}
