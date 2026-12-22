package yggdrasil.hermod.authoring.recovery

import com.fasterxml.jackson.databind.JsonNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import yggdrasil.hermod.registry.GovernanceEventLedger
import yggdrasil.hermod.registry.GovernanceEventLedger.Stored
import yggdrasil.hermod.registry.StreamEntry
import java.security.MessageDigest

/** H3-01, H3-03 and H3-04 on the rules alone (no web context, no DB); H3-02 is in the registry's ledger test. */
class GovernanceRecoveryTest {

    private fun sha(t: String) = MessageDigest.getInstance("SHA-256").digest(t.toByteArray()).joinToString("") { "%02x".format(it) }
    private val tokens = RecoveryTokens.parse(
        """
        {"consumer": "twin-1", "sha256": "${sha("token-1")}", "streams": ["line-1"]}
        {"consumer": "twin-2", "sha256": "${sha("token-2")}", "streams": ["line-2"]}
        """.trimIndent()
    )
    private val line1 = StreamEntry("line-1", "Hermod", "Governance", "line-1-equipment")

    /** In-memory ledger over fixed events; counts every read so H3-04 can show nothing else is touched. */
    private class FakeLedger(val rows: List<Stored>) : GovernanceEventLedger({ error("no db") }) {
        var reads = 0
        override fun after(scope: String, position: Long, limit: Int) =
            rows.filter { it.scope == scope && it.position > position }.sortedBy { it.position }.take(limit).also { reads++ }
        override fun terminalSnapshot(scope: String): Snapshot {
            reads++
            val mine = rows.filter { it.scope == scope }
            return Snapshot(mine.maxOfOrNull { it.position } ?: 0L, mine.filter { isTerminal(it.eventType) }.sortedBy { it.position })
        }
        override fun append(slot: Slot, eventType: String, occurredAt: Long, render: (String, Long) -> String) = error("read only")
        override fun markPublished(eventId: String, atMillis: Long) = error("read only")
    }

    private fun event(scope: String, pos: Long, type: String = "CONFIRMED", key: String = "recipe.rpmSetpoint", value: Double = 1500.0) =
        Stored("evt-$scope-$pos", scope, pos, "inst-$pos", "wf-$pos", pos, type, if (type == "RECONCILING") 1 else 2, pos * 10,
            """{"type":"$type","runId":"wf-$pos","eventId":"evt-$scope-$pos","position":$pos,"stream":"$scope",""" +
                """"compOutcome":"NONE","nodes":[{"logicalKey":"$key","value":$value,"outcome":"CONFIRMED"}]}""", null)

    private fun recovery(rows: List<Stored>, t: RecoveryTokens? = tokens) = GovernanceRecovery(t, line1, FakeLedger(rows))
    private val auth1 = "Bearer token-1"

    @Suppress("UNCHECKED_CAST") private fun body(r: GovernanceRecovery.Reply) = r.body as Map<String, Any?>
    @Suppress("UNCHECKED_CAST") private fun events(r: GovernanceRecovery.Reply) = body(r)["events"] as List<JsonNode>

    @Test fun `H3-01 205 events page as 100, 100 and 5 in position order with no gap or repeat, and an empty page keeps the cursor`() {
        val rec = recovery((1L..205L).map { event("line-1", it) })
        val seen = mutableListOf<Long>(); var after = 0L; val sizes = mutableListOf<Int>()
        do {
            val r = rec.events(auth1, "line-1", after.toString(), "100")
            assertEquals(200, r.status)
            val page = events(r).map { it["position"].asLong() }
            sizes += page.size; seen += page
            after = body(r)["nextPosition"] as Long
        } while (body(r)["hasMore"] == true)
        assertEquals(listOf(100, 100, 5), sizes)
        assertEquals((1L..205L).toList(), seen)
        val empty = rec.events(auth1, "line-1", "205", null)
        assertEquals(emptyList<JsonNode>(), events(empty))
        assertEquals(205L, body(empty)["nextPosition"]); assertEquals(false, body(empty)["hasMore"])
    }

    @Test fun `events are returned as stored, compOutcome included, and nothing is added`() {
        val r = recovery(listOf(event("line-1", 1))).events(auth1, "line-1", null, null)
        val e = events(r).single()
        assertEquals("NONE", e["compOutcome"].asText())
        assertEquals(setOf("type", "runId", "eventId", "position", "stream", "compOutcome", "nodes"), e.fieldNames().asSequence().toSet())
    }

    @Test fun `H3-03 the API is disabled without a token file, and a missing or wrong token is 401 with a Bearer challenge`() {
        assertEquals(404, recovery(emptyList(), t = null).events(auth1, "line-1", null, null).status)
        for (a in listOf(null, "", "Bearer ", "Bearer nope", "Basic token-1", "token-1")) {
            val r = recovery(emptyList()).events(a, "line-1", null, null)
            assertEquals(401, r.status, "authorization '$a'")
            assertEquals("Bearer", r.headers["WWW-Authenticate"])
        }
    }

    @Test fun `H3-03 bad parameters are 400`() {
        val rec = recovery(emptyList())
        for ((after, limit) in listOf("-1" to null, "x" to null, null to "0", null to "501", null to "ten")) {
            assertEquals(400, rec.events(auth1, "line-1", after, limit).status, "after=$after limit=$limit")
        }
        assertEquals(400, rec.events(auth1, null, null, null).status)
        assertEquals(400, rec.snapshot(auth1, " ").status)
    }

    @Test fun `H3-03 a stream the token does not list is 403, a listed stream not served here is 404, and no other stream leaks`() {
        // Two streams with the same logical key in one ledger; the token for line-1 sees only line-1.
        val rows = listOf(event("line-1", 1, value = 1500.0), event("line-2", 1, value = 999.0), event("line-2", 2, value = 998.0))
        val rec = recovery(rows)
        val forbidden = rec.events(auth1, "line-2", null, null)
        assertEquals(403, forbidden.status)
        assertFalse(forbidden.body.toString().contains("line-2") || forbidden.body.toString().contains("999"))
        assertEquals(403, rec.snapshot(auth1, "line-2").status)
        assertEquals(404, rec.events("Bearer token-2", "line-2", null, null).status)   // allowed, but this deployment serves line-1
        val own = rec.events(auth1, "line-1", null, null)
        assertEquals(listOf("line-1"), events(own).map { it["stream"].asText() })
        val snap = rec.snapshot(auth1, "line-1")
        assertFalse(snap.body.toString().contains("line-2"))
    }

    @Test fun `the snapshot holds the latest terminal event of every key and the position it was read at`() {
        val rows = listOf(
            event("line-1", 1, key = "recipe.rpmSetpoint", value = 1400.0),
            event("line-1", 2, key = "recipe.tempSetpoint", value = 80.0),
            event("line-1", 3, type = "RECON_FAILED", key = "recipe.rpmSetpoint", value = 1500.0),
            event("line-1", 4, type = "RECONCILING", key = "recipe.rpmSetpoint", value = 1600.0),   // not terminal
        )
        val r = recovery(rows).snapshot(auth1, "line-1")
        assertEquals(200, r.status)
        assertEquals(4L, body(r)["position"])
        @Suppress("UNCHECKED_CAST") val keys = body(r)["keys"] as List<Map<String, Any?>>
        assertEquals(listOf("recipe.rpmSetpoint", "recipe.tempSetpoint"), keys.map { it["logicalKey"] })
        val rpm = keys[0]["event"] as JsonNode
        assertEquals(3L to "RECON_FAILED", rpm["position"].asLong() to rpm["type"].asText())
    }

    /** A terminal event of [generation] for the rpm key at [pos]; the generation is in the row and in the body. */
    private fun generationEvent(pos: Long, generation: Long?, type: String) =
        Stored("evt-line-1-$pos", "line-1", pos, "inst-g$generation", "wf-g$generation", generation, type,
            if (type == "RECONCILING") 1 else 2, pos * 10,
            """{"type":"$type","position":$pos""" + (generation?.let { ""","runGeneration":$it""" } ?: "") +
                ""","nodes":[{"logicalKey":"recipe.rpmSetpoint"}]}""", null)

    private fun snapshotOf(vararg rows: Stored): Pair<Long?, String> {
        @Suppress("UNCHECKED_CAST") val keys = body(recovery(rows.toList()).snapshot(auth1, "line-1"))["keys"] as List<Map<String, Any?>>
        val e = keys.single()["event"] as JsonNode
        return e["runGeneration"]?.asLong() to e["type"].asText()
    }

    @Test fun `the snapshot keeps the larger run generation of a key, whichever was stored last`() {
        assertEquals(2L to "CONFIRMED", snapshotOf(generationEvent(1, 1, "RECON_FAILED"), generationEvent(2, 2, "CONFIRMED")))
        // the older execution's terminal event is stored after the newer one's: it does not replace it
        assertEquals(2L to "CONFIRMED", snapshotOf(generationEvent(1, 2, "CONFIRMED"), generationEvent(2, 1, "RECON_FAILED")))
        // within one generation the later position still wins
        assertEquals(2L to "RECON_FAILED", snapshotOf(generationEvent(1, 2, "CONFIRMED"), generationEvent(2, 2, "RECON_FAILED")))
        // an event with a generation is never replaced by one without; one without is replaced by one with
        assertEquals(1L to "CONFIRMED", snapshotOf(generationEvent(1, 1, "CONFIRMED"), generationEvent(2, null, "RECON_FAILED")))
        assertEquals(1L to "CONFIRMED", snapshotOf(generationEvent(1, null, "RECON_FAILED"), generationEvent(2, 1, "CONFIRMED")))
    }

    @Test fun `H3-04 a GET only reads the ledger`() {
        val ledger = FakeLedger(listOf(event("line-1", 1)))
        val rec = GovernanceRecovery(tokens, line1, ledger)
        rec.events(auth1, "line-1", null, null); rec.snapshot(auth1, "line-1")
        assertEquals(2, ledger.reads)   // the fake refuses any write; no engine or MQTT client is reachable from here
    }

    @Test fun `token file rules`() {
        assertNull(RecoveryTokens.fromEnv { null })
        assertTrue(tokens.authenticate("token-1")!!.streams == setOf("line-1"))
        assertNull(tokens.authenticate("token-3"))
        assertFalse(tokens.authenticate("token-1").toString().contains(sha("token-1")))   // the hash is not printed
        for (bad in listOf("", """{"consumer":"a","sha256":"ABC","streams":["x"]}""",
                           """{"consumer":"a","sha256":"${sha("t")}","streams":[]}""",
                           """{"consumer":"a","sha256":"${sha("t")}","streams":["x"],"token":"t"}""",
                           """{"consumer":"a","sha256":"${sha("t")}","streams":["x"]}""" + "\n" + """{"consumer":"b","sha256":"${sha("t")}","streams":["y"]}""")) {
            assertThrows(IllegalArgumentException::class.java) { RecoveryTokens.parse(bad) }
        }
    }
}
