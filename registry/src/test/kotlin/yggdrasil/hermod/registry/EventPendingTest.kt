package yggdrasil.hermod.registry

import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** H2 item 7 on a real Postgres: the event-creation pending row is written with the final status and released with the event. */
class EventPendingTest {
    @BeforeTest fun reset() {
        RegistryDbSupport.reset()
        RegistryDbSupport.connection().use {
            it.createStatement().execute("TRUNCATE run_index, governance_event, event_counter, event_pending")
        }
    }

    private val runs = RunStore(RegistryDbSupport::connection)
    private val ledger = GovernanceEventLedger(RegistryDbSupport::connection)
    private fun slot(id: String) = GovernanceEventLedger.Slot(id, "line-1", "run-$id", 3L)
    private fun pending(id: String, status: String = "FAILED") = GovernanceEventLedger.Pending(slot(id), status, "conductor", "wf:1")
    private fun body(eventId: String, position: Long) = """{"eventId":"$eventId","position":$position}"""
    private fun recorded(id: String) = runs.record("run-$id", "wf", "1", "{}", "conductor", id)

    @Test fun `the pending row is written with the final status, once, and carries the pinned execution`() {
        recorded("a")
        runs.markTerminal("run-a", "FAILED", "NONE", pending("a"))
        runs.markTerminal("run-a", "COMPLETED", "NONE", pending("a", "COMPLETED"))   // write-once: no second row, no overwrite
        val p = ledger.creationPending(10).single()
        assertEquals(pending("a"), p)
        assertEquals("FAILED", runs.get("run-a")!!.finalStatus)
        assertEquals(GovernanceEventLedger.Backlog(creation = 1, publish = 0), ledger.backlog())
    }

    @Test fun `storing the terminal event releases the pending row in the same commit`() {
        recorded("a")
        runs.markTerminal("run-a", "FAILED", "NONE", pending("a"))
        assertNotNull(ledger.append(slot("a"), "RECONCILING", 1L, ::body))
        assertEquals(1, ledger.creationPending(10).size)                   // a RECONCILING does not release it
        assertNotNull(ledger.append(slot("a"), "RECON_FAILED", 2L, ::body))
        assertTrue(ledger.creationPending(10).isEmpty())
        assertEquals(GovernanceEventLedger.Backlog(creation = 0, publish = 1), ledger.backlog())   // RECONCILING overtaken
    }

    @Test fun `no pending row is written for an execution whose terminal event is already stored`() {
        recorded("a")
        assertNotNull(ledger.append(slot("a"), "CONFIRMED", 1L, ::body))     // decided live, before the archive write
        runs.markTerminal("run-a", "COMPLETED", "NONE", pending("a", "COMPLETED"))
        assertTrue(ledger.creationPending(10).isEmpty())
        assertEquals("COMPLETED", runs.get("run-a")!!.finalStatus)
    }

    @Test fun `a refused second terminal still releases a pending row left behind, without using a position`() {
        recorded("a")
        assertNotNull(ledger.append(slot("a"), "CONFIRMED", 1L, ::body))
        RegistryDbSupport.connection().use {                                // a row left by a crash between the two writes
            it.createStatement().execute(
                "INSERT INTO event_pending(execution_instance_id, run_id, final_status, engine, workflow) VALUES ('a','run-a','COMPLETED','conductor','wf:1')")
        }
        assertNull(ledger.append(slot("a"), "CONFIRMED", 2L, ::body))
        assertTrue(ledger.creationPending(10).isEmpty())
        assertEquals(2L, assertNotNull(ledger.append(slot("b"), "CONFIRMED", 3L, ::body)).position)
    }

    @Test fun `a failed creation attempt is counted and the row stays pending`() {
        recorded("a")
        runs.markTerminal("run-a", "FAILED", "NONE", pending("a"))
        ledger.creationFailed("a", "java.lang.RuntimeException: comp ledger unreachable")
        ledger.creationFailed("a", "again")
        val p = ledger.creationPending(10).single()
        assertEquals(2, p.attempts)
        assertEquals("again", p.lastError)
    }

    @Test fun `a failing pending write rolls back the final status with it`() {
        recorded("a")
        RegistryDbSupport.connection().use { it.createStatement().execute("ALTER TABLE event_pending ADD CONSTRAINT no_writes CHECK (false)") }
        try {
            runCatching { runs.markTerminal("run-a", "FAILED", "NONE", pending("a")) }
            assertNull(runs.get("run-a")!!.finalStatus)                     // the reconciler sees it terminal again next sweep
        } finally {
            RegistryDbSupport.connection().use { it.createStatement().execute("ALTER TABLE event_pending DROP CONSTRAINT no_writes") }
        }
    }
}
