package yggdrasil.hermod.authoring

import yggdrasil.hermod.registry.ControlLease
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ControlLeaderTest {
    private class FakeLease : ControlLease("t", "me", 12_000, { error("no db") }) {
        var answer: () -> Long? = { null }
        var released = 0
        override fun renew() = answer()
        override fun release() { released++ }
    }

    private var clock = -5L   // nanoTime may be negative
    private val lease = FakeLease()
    private val seen = LinkedBlockingQueue<String>()
    private val leader = ControlLeader(lease) { clock }.apply { onChange { seen += it.toString() } }
    private fun told(n: Int) = List(n) { seen.poll(5, TimeUnit.SECONDS) }
    private fun seconds(n: Long) { clock += TimeUnit.SECONDS.toNanos(n) }

    @Test fun `it leads while the lease is its own, and tells each change once`() {
        leader.tick(); assertFalse(leader.leads)
        lease.answer = { 3 }
        leader.tick(); leader.tick(); assertEquals(3L, leader.term)
        lease.answer = { null }
        leader.tick(); assertFalse(leader.leads)
        assertEquals(listOf<String?>("3", "null"), told(2)); assertNull(seen.poll())
    }

    @Test fun `a database that does not answer leaves it the time it had, counted from the last renewal`() {
        lease.answer = { seconds(1); 3 }     // the renewal itself took a second
        leader.tick()
        lease.answer = { error("gone") }
        seconds(10); leader.tick(); assertTrue(leader.leads)
        seconds(1); leader.look(); assertFalse(leader.leads)
        assertEquals(listOf<String?>("3", "null"), told(2))
    }

    @Test fun `a lease taken again ends the old term before the new one begins`() {
        lease.answer = { 3 }; leader.tick()
        lease.answer = { 5 }; leader.tick()
        assertEquals(listOf<String?>("3", "null", "5"), told(3))
    }

    @Test fun `closing it ends what it led and gives the lease up`() {
        lease.answer = { 3 }; leader.tick(); leader.close()
        assertEquals(listOf<String?>("3", "null"), told(2)); assertEquals(1, lease.released); assertFalse(leader.leads)
        val other = FakeLease(); ControlLeader(other).close(); assertEquals(0, other.released)
    }
}
