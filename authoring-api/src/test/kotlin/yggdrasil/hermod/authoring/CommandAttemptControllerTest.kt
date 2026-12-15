package yggdrasil.hermod.authoring

import yggdrasil.hermod.opcua.ncmd.Attempt
import yggdrasil.hermod.opcua.ncmd.AttemptKey
import yggdrasil.hermod.opcua.ncmd.AttemptState
import yggdrasil.hermod.opcua.ncmd.InMemoryCommandAttemptStore
import yggdrasil.hermod.opcua.ncmd.LateResponse
import kotlin.test.Test
import kotlin.test.assertEquals

/** R02 C7: the operator's resolution endpoint. */
class CommandAttemptControllerTest {
    private val store = InMemoryCommandAttemptStore()
    private val ctl = CommandAttemptController(store).apply { now = { 42L } }
    private val key = AttemptKey("ei-B", "stageRecipe", "recipe.rpmSetpoint")

    private fun unconfirmed(cmd: String) {
        store.insert(Attempt(key, 1, cmd, "write", "ns=2;s=Recipe/Rpm", "1500", true, "1400.0", AttemptState.SENDING, "", 1))
        store.settle(cmd, AttemptState.UNCONFIRMED, "no answer", 2)
    }
    private val ok = CommandAttemptController.ResolveRequest("operator-1", "APPLIED", "read-back 1500.0", "")

    @Test fun `lists open unconfirmed attempts and shows late responses`() {
        unconfirmed("c1")
        store.recordLate(LateResponse("c1", true, "ok", 3, false))
        assertEquals(listOf("c1"), ctl.unconfirmed().map { it["cmdId"] })
        @Suppress("UNCHECKED_CAST")
        val body = ctl.get("c1").body as Map<String, Any?>
        assertEquals("UNCONFIRMED", body["state"]); assertEquals(1, (body["lateResponses"] as List<*>).size)
        assertEquals(404, ctl.get("nope").statusCode.value())
    }

    @Test fun `a resolution is recorded once and closes the attempt`() {
        unconfirmed("c2")
        assertEquals(200, ctl.resolve("c2", ok).statusCode.value())
        assertEquals(42L, store.resolution("c2")!!.resolvedAtMs)
        assertEquals(409, ctl.resolve("c2", ok.copy(outcome = "NOT_APPLIED")).statusCode.value())
        assertEquals(emptyList(), ctl.unconfirmed())
    }

    @Test fun `invalid, unknown and not-unconfirmed requests are refused`() {
        unconfirmed("c3")
        assertEquals(400, ctl.resolve("c3", ok.copy(outcome = "MAYBE")).statusCode.value())
        assertEquals(400, ctl.resolve("c3", ok.copy(evidence = " ")).statusCode.value())
        assertEquals(400, ctl.resolve("c3", ok.copy(resolvedBy = null)).statusCode.value())
        assertEquals(404, ctl.resolve("nope", ok).statusCode.value())
        store.insert(Attempt(key, 2, "c4", "write", "ns=2;s=Recipe/Rpm", "1500", true, "1400.0", AttemptState.SENDING, "", 1))
        store.settle("c4", AttemptState.APPLIED, "ok", 2)
        assertEquals(409, ctl.resolve("c4", ok).statusCode.value())
    }
}
