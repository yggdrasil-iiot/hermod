package yggdrasil.hermod.registry

import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ControlLeaseTest {
    private val name = "t-${UUID.randomUUID()}"
    private fun lease(holder: String, ttlMs: Long = 60_000) = ControlLease(name, holder, ttlMs, RegistryDbSupport::connection)

    @BeforeTest fun setup() = RegistryDbSupport.reset()

    @Test fun `one holds it, and keeps its term while it renews`() {
        val a = lease("a"); val b = lease("b")
        assertEquals(1L, a.renew()); assertNull(b.renew()); assertEquals(1L, a.renew())
        b.release()                              // not its own: nothing happens
        assertNull(b.renew())
    }

    @Test fun `another takes it when it runs out or is given up, in a new term`() {
        val a = lease("a", ttlMs = 300); val b = lease("b")
        assertEquals(1L, a.renew()); assertNull(b.renew())
        Thread.sleep(400)
        assertEquals(2L, b.renew()); assertNull(a.renew())
        b.release()
        assertEquals(3L, a.renew())
        a.release()
        assertEquals(4L, a.renew())              // the same holder after a gap: a new term as well
    }

    @Test fun `of many that ask at once, one gets it`() {
        RegistryDbSupport.connection().use { it.createStatement().execute("DROP TABLE IF EXISTS control_lease") }   // the first use creates it
        val pool = Executors.newFixedThreadPool(8)
        try {
            val terms = pool.invokeAll(List(8) { i -> Callable { lease("h$i").renew() } }).map { it.get() }
            assertEquals(listOf(1L), terms.filterNotNull())
        } finally { pool.shutdown() }
    }
}
