package yggdrasil.hermod.opcua.ncmd

import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Postgres attempt store keeps the same rules as the in-memory one (R02 C1, C6, C7). */
@Testcontainers
class JdbcCommandAttemptStoreTest {
    companion object {
        @Container @JvmField
        val pg = PostgreSQLContainer<Nothing>("postgres:16").apply { withDatabaseName("hermod_test") }
    }

    private val store = JdbcCommandAttemptStore { DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password) }
    private fun key(n: String) = AttemptKey("ei-$n", "stageRecipe", "recipe.rpmSetpoint")
    private fun attempt(k: AttemptKey, no: Int, cmd: String) =
        Attempt(k, no, cmd, "write", "ns=2;s=Recipe/Rpm", "1500", true, "1400.0", AttemptState.SENDING, "", 10L * no)

    @Test fun `attempts are keyed by request and attempt number, and a cmdId is never reused`() {
        val k = key("1")
        assertTrue(store.insert(attempt(k, 1, "c1-1")))
        assertFalse(store.insert(attempt(k, 1, "c1-other")))           // same (key, attemptNo)
        assertFalse(store.insert(attempt(key("1b"), 1, "c1-1")))       // same cmdId
        assertTrue(store.insert(attempt(k, 2, "c1-2")))
        assertEquals("c1-2", store.latest(k)!!.cmdId); assertEquals("c1-1", store.first(k)!!.cmdId)
        assertEquals("1400.0", store.first(k)!!.prior)
    }

    @Test fun `settle moves only a SENDING attempt`() {
        val k = key("2"); store.insert(attempt(k, 1, "c2"))
        assertTrue(store.settle("c2", AttemptState.UNCONFIRMED, "no answer", 99))
        assertFalse(store.settle("c2", AttemptState.APPLIED, "late", 100))
        val a = store.byCmdId("c2")!!
        assertEquals(AttemptState.UNCONFIRMED, a.state); assertEquals(99L, a.answeredAtMs)
    }

    @Test fun `a resolution is accepted once, and only for an UNCONFIRMED attempt`() {
        val k = key("3"); store.insert(attempt(k, 1, "c3"))
        val r = Resolution("c3", "operator-1", 5, ResolutionOutcome.APPLIED, "read-back", "")
        assertFalse(store.resolve(r))                                  // still SENDING
        store.settle("c3", AttemptState.UNCONFIRMED, "no answer", 1)
        assertTrue(store.openUnconfirmed().any { it.cmdId == "c3" })
        assertTrue(store.resolve(r))
        assertFalse(store.resolve(r.copy(resolvedBy = "operator-2", outcome = ResolutionOutcome.NOT_APPLIED)))
        assertEquals("operator-1", store.resolution("c3")!!.resolvedBy)
        assertTrue(store.openUnconfirmed().none { it.cmdId == "c3" })
    }

    @Test fun `workers that start together all find the tables, and one late response is stored once`() {
        DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { c ->
            c.createStatement().use { it.execute("CREATE SCHEMA IF NOT EXISTS together; DROP TABLE IF EXISTS together.command_attempt, together.command_resolution, together.command_late_response") }
        }
        val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
        try {
            val url = pg.jdbcUrl + (if ("?" in pg.jdbcUrl) "&" else "?") + "currentSchema=together"
            val stores = List(8) { JdbcCommandAttemptStore { DriverManager.getConnection(url, pg.username, pg.password) } }
            pool.invokeAll(stores.mapIndexed { i, s -> java.util.concurrent.Callable { s.recordLate(LateResponse("c5", true, "ok", i.toLong(), false)) } }).forEach { it.get() }
            assertEquals(1, stores[0].lateResponses("c5").size)
        } finally { pool.shutdown() }
    }

    @Test fun `late responses are kept in arrival order`() {
        store.recordLate(LateResponse("c4", true, "ok", 1, false))
        store.recordLate(LateResponse("c4", true, "dup", 2, true))
        assertEquals(listOf("ok", "dup"), store.lateResponses("c4").map { it.detail })
        assertNull(store.byCmdId("c4"))
    }
}
