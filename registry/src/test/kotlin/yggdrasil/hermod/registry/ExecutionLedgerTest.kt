package yggdrasil.hermod.registry

import yggdrasil.hermod.registry.ExecutionLedger.Claim
import yggdrasil.hermod.registry.ExecutionLedger.State
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** R01 D1-D5 on a real Postgres (docs/contracts/r01-execution-instance.md). */
class ExecutionLedgerTest {
    @BeforeTest fun reset() {
        RegistryDbSupport.reset()
        RegistryDbSupport.connection().use {
            it.createStatement().execute("TRUNCATE execution_instance, execution_request, stream_counter")
        }
    }

    private fun ledger(stream: String? = "line-1") = ExecutionLedger(RegistryDbSupport::connection, stream)

    @Test fun `a start issues a pending instance with the stream's next generation`() {
        val l = ledger()
        val a = assertIs<Claim.Issued>(l.claimStart("k1", "RUN", "wf@1", "run-a")).instance
        assertEquals(State.PENDING_START, a.state)
        assertEquals(1L, a.runGeneration)
        assertEquals("line-1", a.streamId)
        l.markStarted(a.id, "run-a")
        assertEquals(State.ACTIVE, l.get(a.id)!!.state)
        l.end(a.id)
        val b = assertIs<Claim.Issued>(l.claimStart("k2", "RUN", "wf@1", "run-b")).instance
        assertEquals(2L, b.runGeneration)
    }

    @Test fun `the same key twice gives one instance and the request it was first used for`() {
        val l = ledger()
        val a = assertIs<Claim.Issued>(l.claimStart("k1", "RUN", "wf@1", "run-a")).instance
        val again = assertIs<Claim.Repeat>(l.claimStart("k1", "RUN", "wf@1", "run-other"))
        assertEquals(a.id, again.instance!!.id)
        assertEquals(ExecutionLedger.Request("RUN", "wf@1", a.id), again.request)
        assertEquals(1, count("execution_instance"))
    }

    @Test fun `a second start while one execution of the stream is not terminal is busy (D3)`() {
        val l = ledger()
        val a = assertIs<Claim.Issued>(l.claimStart("k1", "RUN", "wf@1", "run-a")).instance
        assertEquals(a.id, assertIs<Claim.Busy>(l.claimStart("k2", "RUN", "wf@1", "run-b")).active.id)
        l.markStarted(a.id, "run-a")
        assertIs<Claim.Busy>(l.claimStart("k2", "RUN", "wf@1", "run-b"))
        l.endForRun("run-a")
        assertIs<Claim.Issued>(l.claimStart("k2", "RUN", "wf@1", "run-b"))
    }

    @Test fun `concurrent starts in one stream issue exactly one instance and one generation`() {
        val l = ledger()
        val pool = Executors.newFixedThreadPool(8)
        val claims = try {
            (1..8).map { i -> pool.submit(Callable { l.claimStart("k$i", "RUN", "wf@1", "run-$i") }) }.map { it.get() }
        } finally { pool.shutdown() }
        assertEquals(1, claims.count { it is Claim.Issued })
        assertEquals(7, claims.count { it is Claim.Busy })
        assertEquals(1, count("execution_instance"))
    }

    @Test fun `without a stream there is no generation and no one-active rule`() {
        val l = ledger(stream = null)
        val a = assertIs<Claim.Issued>(l.claimStart("k1", "RUN", "wf@1", "run-a")).instance
        val b = assertIs<Claim.Issued>(l.claimStart("k2", "RUN", "wf@1", "run-b")).instance
        assertNull(a.runGeneration); assertNull(b.streamId)
        assertNull(l.activeInStream())
    }

    @Test fun `a full re-run ends the earlier instance and issues a new one with the next generation (D4)`() {
        val l = ledger()
        val a = assertIs<Claim.Issued>(l.claimStart("k1", "RUN", "wf@1", null)).instance
        l.markStarted(a.id, "wf-1")
        val b = assertIs<Claim.Issued>(l.claimRerun("r1", "wf-1", a.id)).instance
        assertNotEquals(a.id, b.id)
        assertEquals(2L, b.runGeneration)
        assertEquals(ExecutionLedger.Origin.RERUN, b.origin)
        assertEquals(a.id, b.previousInstanceId)
        assertEquals(State.ENDED, l.get(a.id)!!.state)
        // The same re-run key again: the same instance, no new generation.
        assertEquals(b.id, assertIs<Claim.Repeat>(l.claimRerun("r1", "wf-1", b.id)).instance!!.id)
        assertEquals(2L, single("SELECT last_generation FROM stream_counter"))
    }

    @Test fun `a resume links the key to the current instance and issues nothing (D4)`() {
        val l = ledger()
        val a = assertIs<Claim.Issued>(l.claimStart("k1", "RUN", "wf@1", "run-a")).instance
        assertEquals(a.id, assertIs<Claim.Linked>(l.claimResume("r1", "run-a", a.id)).executionInstanceId)
        assertIs<Claim.Repeat>(l.claimResume("r1", "run-a", a.id))
        assertEquals(1, count("execution_instance"))
        l.releaseResume("r1")
        assertIs<Claim.Linked>(l.claimResume("r1", "run-a", a.id))
    }

    @Test fun `a refused re-run keeps its instance and reason as evidence`() {
        val l = ledger()
        val a = assertIs<Claim.Issued>(l.claimStart("k1", "RUN", "wf@1", null)).instance
        l.markStarted(a.id, "wf-1")
        val b = assertIs<Claim.Issued>(l.claimRerun("r1", "wf-1", a.id)).instance
        l.refuse(b.id, "missing executionInstanceId")
        val stored = l.get(b.id)!!
        assertEquals(State.REFUSED, stored.state)
        assertEquals("missing executionInstanceId", stored.refusal)
        assertNull(l.activeInStream())   // a refused instance does not hold the stream
    }

    @Test fun `an abandoned start frees the key and the stream`() {
        val l = ledger()
        val a = assertIs<Claim.Issued>(l.claimStart("k1", "RUN", "wf@1", "run-a")).instance
        l.abandon("k1", a.id)
        assertNull(l.get(a.id)); assertNull(l.request("k1"))
        val again = assertIs<Claim.Issued>(l.claimStart("k1", "RUN", "wf@1", "run-a")).instance
        assertTrue(again.runGeneration!! > a.runGeneration!!)   // a generation is never reused
    }

    private fun count(table: String): Int = single("SELECT count(*) FROM $table").toInt()
    private fun single(sql: String): Long = RegistryDbSupport.connection().use { c ->
        c.createStatement().use { s -> s.executeQuery(sql).use { rs -> rs.next(); rs.getLong(1) } }
    }
}
