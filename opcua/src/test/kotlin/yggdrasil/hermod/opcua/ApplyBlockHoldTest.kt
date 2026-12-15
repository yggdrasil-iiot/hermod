package yggdrasil.hermod.opcua

import yggdrasil.hermod.opcua.ncmd.FakeMqttTransport
import yggdrasil.hermod.opcua.ncmd.InMemoryCommandAttemptStore
import yggdrasil.hermod.opcua.ncmd.NcmdResponse
import yggdrasil.hermod.opcua.ncmd.Resolution
import yggdrasil.hermod.opcua.ncmd.ResolutionOutcome
import yggdrasil.hermod.opcua.ncmd.SparkplugNcmdApplyPort
import yggdrasil.hermod.opcua.ncmd.SpbCodec
import yggdrasil.hermod.sdk.BlockInput
import yggdrasil.hermod.sdk.CommandUnconfirmed
import yggdrasil.hermod.sdk.PermanentBlockFailure
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** R02 C3 at the apply blocks: an unconfirmed command holds the step instead of failing it. */
class ApplyBlockHoldTest {
    private val model = SiteModel.fromClasspath()
    private val policy = CommandPolicy.fromClasspath()
    private val result = "bifrost/Bifrost:Line1/RESULT/recipe-edge-cmd"

    /** A bridge whose device holds one value per node; it answers every command unless [silent]. */
    private class Device(val fake: FakeMqttTransport, val result: String) {
        val values = mutableMapOf("ns=2;s=Recipe/Rpm" to "1400.0")
        var silent = false
        var writes = 0
        init {
            fake.onPublish { _, bytes ->
                val c = SpbCodec.decodeCommand(bytes)
                val resp = when (c.op) {
                    "read" -> NcmdResponse(c.cmdId, true, value = values[c.name], good = true)
                    "write" -> { writes++; values[c.name] = c.value.toString(); NcmdResponse(c.cmdId, true, detail = "ok") }
                    else -> NcmdResponse(c.cmdId, true, detail = "rising-edge confirmed")
                }
                if (!silent || c.op == "read") fake.deliver(result, SpbCodec.encodeResponse(resp))
            }
        }
    }

    private val input = BlockInput(rows = listOf(mapOf("id" to "recipe.rpmSetpoint", "val" to "1500")),
        runId = "wf-1", executionInstanceId = "ei-B", stepId = "stageRecipe")

    @Test fun `a write with no answer holds, keeps its first prior, and goes on after a resolution without resending`() {
        val fake = FakeMqttTransport(); val device = Device(fake, result); val store = InMemoryCommandAttemptStore()
        var n = 0
        val port = SparkplugNcmdApplyPort(fake, "Bifrost:Line1", "recipe-edge-cmd", deadlineMs = 100,
            idgen = { "cmd-${++n}" }, attempts = store)
        val block = OpcUaWriteBlock(apply = port, model = model, policy = policy)

        device.silent = true
        val held = assertFailsWith<CommandUnconfirmed> { block.forward(input) }
        assertEquals("cmd-2", held.cmdId)                     // cmd-1 was the prior read
        assertEquals("1500.0", device.values["ns=2;s=Recipe/Rpm"])   // the device did apply it
        device.silent = false

        // The engine runs the held step again: nothing is sent, the hold continues.
        assertFailsWith<CommandUnconfirmed> { block.forward(input) }
        assertEquals(1, device.writes)

        store.resolve(Resolution("cmd-2", "operator-1", 1, ResolutionOutcome.APPLIED, "read-back 1500.0", ""))
        val out = block.forward(input)
        assertEquals(1, device.writes)
        // Compensation would restore the value read before the first attempt, not the step's own write.
        assertTrue(out.boundState["priorSetpoints"]!!.contains("1400.0"), out.boundState.toString())
    }

    @Test fun `a refused write still fails the step permanently`() {
        val fake = FakeMqttTransport()
        fake.onPublish { _, bytes ->
            val c = SpbCodec.decodeCommand(bytes)
            fake.deliver(result, SpbCodec.encodeResponse(
                if (c.op == "read") NcmdResponse(c.cmdId, true, value = "1400.0", good = true)
                else NcmdResponse(c.cmdId, false, detail = "no-matching-rule")))
        }
        val port = SparkplugNcmdApplyPort(fake, "Bifrost:Line1", "recipe-edge-cmd", deadlineMs = 100, attempts = InMemoryCommandAttemptStore())
        assertFailsWith<PermanentBlockFailure> { OpcUaWriteBlock(apply = port, model = model, policy = policy).forward(input) }
    }

    @Test fun `an activation with no answer holds the step`() {
        val fake = FakeMqttTransport(); val device = Device(fake, result).apply { silent = true }
        val port = SparkplugNcmdApplyPort(fake, "Bifrost:Line1", "recipe-edge-cmd", deadlineMs = 50, attempts = InMemoryCommandAttemptStore())
        // The block asks for a 30 s confirm budget; this untracked wrapper shortens it to keep the test fast.
        val block = OpcUaCallBlock(apply = object : yggdrasil.hermod.sdk.ApplyPort by port {
            override fun call(commandNodeId: String, doneNodeId: String, timeoutMs: Long, doneClear: yggdrasil.hermod.sdk.DoneClearMode) =
                port.call(commandNodeId, doneNodeId, 10, doneClear)
        }, model = model)
        assertFailsWith<CommandUnconfirmed> { block.forward(input) }
        assertEquals(0, device.writes)
    }
}
