package yggdrasil.hermod.registry

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** R01 D6 and D8 on a real Postgres (docs/contracts/r01-execution-instance.md). */
class GovernanceEventLedgerTest {
    @BeforeTest fun reset() {
        RegistryDbSupport.reset()
        RegistryDbSupport.connection().use { it.createStatement().execute("TRUNCATE governance_event, event_counter") }
    }

    private val ledger = GovernanceEventLedger(RegistryDbSupport::connection)
    private fun slot(id: String, stream: String? = "line-1", gen: Long? = 1L) = GovernanceEventLedger.Slot(id, stream, "run-$id", gen)
    private fun body(eventId: String, position: Long) = """{"eventId":"$eventId","position":$position}"""

    @Test fun `each event gets its own id and the next position of its stream`() {
        val a = assertNotNull(ledger.append(slot("a", gen = 1), "RECONCILING", 100L, ::body))
        val b = assertNotNull(ledger.append(slot("a", gen = 1), "CONFIRMED", 200L, ::body))
        val c = assertNotNull(ledger.append(slot("b", gen = 2), "RECON_FAILED", 300L, ::body))
        assertEquals(listOf(1L, 2L, 3L), listOf(a, b, c).map { it.position })
        assertEquals(3, listOf(a, b, c).map { it.eventId }.toSet().size)
        assertEquals(listOf(1, 2, 2), listOf(a, b, c).map { it.eventSequence })
        assertEquals(body(a.eventId, 1L), a.eventJson)            // the body is rendered with the issued id and position
        assertEquals(listOf(1L, 1L, 2L), ledger.after("line-1", 0, 10).map { it.runGeneration })
    }

    @Test fun `positions are counted per stream, and events without a stream use their own scope`() {
        ledger.append(slot("a", stream = "line-1"), "CONFIRMED", 1L, ::body)
        ledger.append(slot("b", stream = "line-2"), "CONFIRMED", 1L, ::body)
        val legacy = assertNotNull(ledger.append(slot("legacy:r", stream = null, gen = null), "CONFIRMED", 1L, ::body))
        assertEquals(listOf(1L), ledger.after("line-1", 0, 10).map { it.position })
        assertEquals(listOf(1L), ledger.after("line-2", 0, 10).map { it.position })
        assertEquals(GovernanceEventLedger.NO_STREAM, legacy.scope)
        assertNull(legacy.runGeneration)
    }

    @Test fun `an instance gets at most one RECONCILING and one terminal event, and a refusal leaves no gap`() {
        assertNotNull(ledger.append(slot("a"), "RECONCILING", 1L, ::body))
        assertNull(ledger.append(slot("a"), "RECONCILING", 2L, ::body))
        assertNotNull(ledger.append(slot("a"), "CONFIRMED", 3L, ::body))
        assertNull(ledger.append(slot("a"), "CONFIRMED", 4L, ::body))
        assertNull(ledger.append(slot("a"), "RECON_FAILED", 5L, ::body))       // D6: never a second, different terminal
        val next = assertNotNull(ledger.append(slot("b"), "CONFIRMED", 6L, ::body))
        assertEquals(3L, next.position)
        assertTrue(ledger.has("a", terminal = true)); assertTrue(ledger.has("a", terminal = false))
        assertEquals(listOf("RECONCILING", "CONFIRMED"), ledger.forInstance("a").map { it.eventType })
    }

    @Test fun `a stored event is pending until published, and a RECONCILING overtaken by its terminal is not sent`() {
        val r = assertNotNull(ledger.append(slot("a"), "RECONCILING", 1L, ::body))
        assertEquals(listOf(r.eventId), ledger.unpublished(10).map { it.eventId })
        val t = assertNotNull(ledger.append(slot("a"), "CONFIRMED", 2L, ::body))
        val other = assertNotNull(ledger.append(slot("b"), "RECON_FAILED", 3L, ::body))
        assertEquals(listOf(t.eventId, other.eventId), ledger.unpublished(10).map { it.eventId })
        ledger.markPublished(t.eventId, 99L)
        assertEquals(listOf(other.eventId), ledger.unpublished(10).map { it.eventId })
        assertEquals(99L, ledger.forInstance("a").single { it.eventType == "CONFIRMED" }.publishedAt)
    }

    @Test fun `after pages through the stream in position order without repeats or gaps`() {
        repeat(205) { i -> ledger.append(slot("i$i"), "CONFIRMED", i.toLong(), ::body) }
        val pages = generateSequence(ledger.after("line-1", 0, 100)) { p ->
            if (p.isEmpty()) null else ledger.after("line-1", p.last().position, 100)
        }.takeWhile { it.isNotEmpty() }.toList()
        assertEquals(listOf(100, 100, 5), pages.map { it.size })
        assertEquals((1L..205L).toList(), pages.flatten().map { it.position })
        assertEquals(emptyList(), ledger.after("line-1", 205, 100))
    }

    // H2-04: a later position is never committed before an earlier one, so no event appears behind a cursor already read.
    @Test fun `a slow append holds the next position until it commits`() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            val aHasPosition = CountDownLatch(1)
            val a = pool.submit<GovernanceEventLedger.Stored?> {
                ledger.append(slot("a"), "CONFIRMED", 1L) { id, pos -> aHasPosition.countDown(); Thread.sleep(700); body(id, pos) }
            }
            assertTrue(aHasPosition.await(10, TimeUnit.SECONDS))
            val b = pool.submit<GovernanceEventLedger.Stored?> { ledger.append(slot("b"), "CONFIRMED", 2L, ::body) }
            Thread.sleep(200)
            assertEquals(emptyList(), ledger.after("line-1", 0, 10))   // nothing visible while A is open, B waits
            assertEquals(1L, a.get(10, TimeUnit.SECONDS)!!.position)
            assertEquals(2L, b.get(10, TimeUnit.SECONDS)!!.position)
        } finally { pool.shutdownNow() }
    }

    @Test fun `a rolled-back append gives its position to the next one`() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            val aHasPosition = CountDownLatch(1)
            val a = pool.submit<GovernanceEventLedger.Stored?> {
                ledger.append(slot("a"), "CONFIRMED", 1L) { _, _ -> aHasPosition.countDown(); Thread.sleep(500); error("render failed") }
            }
            assertTrue(aHasPosition.await(10, TimeUnit.SECONDS))
            val b = pool.submit<GovernanceEventLedger.Stored?> { ledger.append(slot("b"), "CONFIRMED", 2L, ::body) }
            assertFailsWith<java.util.concurrent.ExecutionException> { a.get(10, TimeUnit.SECONDS) }
            assertEquals(1L, b.get(10, TimeUnit.SECONDS)!!.position)
            assertEquals(listOf("b"), ledger.after("line-1", 0, 10).map { it.executionInstanceId })
        } finally { pool.shutdownNow() }
    }

    @Test fun `concurrent appends to one stream produce positions 1 to N with no repeats`() {
        val pool = Executors.newFixedThreadPool(8)
        try {
            val futures = (1..40).map { i -> pool.submit<GovernanceEventLedger.Stored?> { ledger.append(slot("c$i"), "CONFIRMED", i.toLong(), ::body) } }
            val positions = futures.map { it.get(30, TimeUnit.SECONDS)!!.position }.sorted()
            assertEquals((1L..40L).toList(), positions)
        } finally { pool.shutdownNow() }
    }

    @Test fun `two observers racing for the same terminal store it once`() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            val results = (1..4).map { i -> pool.submit<GovernanceEventLedger.Stored?> {
                ledger.append(slot("a"), if (i % 2 == 0) "CONFIRMED" else "RECON_FAILED", i.toLong(), ::body)
            } }.map { it.get(30, TimeUnit.SECONDS) }
            assertEquals(1, results.count { it != null })
            assertEquals(1, ledger.forInstance("a").size)
            assertNotEquals(null, ledger.after("line-1", 0, 10).singleOrNull())
        } finally { pool.shutdownNow() }
    }

    // ---- H3-02: snapshot and next page ----

    @Test fun `the snapshot is the latest committed position with its terminal events, and an event committed meanwhile lands after it`() {
        ledger.append(slot("a"), "RECONCILING", 1L, ::body)
        ledger.append(slot("a"), "CONFIRMED", 2L, ::body)
        ledger.append(slot("b"), "RECON_FAILED", 3L, ::body)
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        val slow = pool.submit<GovernanceEventLedger.Stored?> {
            ledger.append(slot("c"), "CONFIRMED", 4L) { id, pos -> entered.countDown(); release.await(10, TimeUnit.SECONDS); body(id, pos) }
        }
        assertTrue(entered.await(10, TimeUnit.SECONDS))           // c holds position 4, not committed yet
        val snap = ledger.terminalSnapshot("line-1")
        release.countDown()
        val c = assertNotNull(slow.get(10, TimeUnit.SECONDS)); pool.shutdown()
        assertEquals(3L, snap.position)
        assertEquals(listOf(2L, 3L), snap.terminals.map { it.position })   // RECONCILING is not part of it
        assertTrue(c.position > snap.position)
        assertEquals(listOf(c.eventId), ledger.after("line-1", snap.position, 10).map { it.eventId })
        assertEquals(0L, ledger.terminalSnapshot("line-2").position)
    }
}
