package yggdrasil.hermod.opcua.ncmd

import yggdrasil.hermod.sdk.ApplyState
import yggdrasil.hermod.sdk.DoneClearMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * R02 C1-C7 at the NCMD apply port, with an in-memory bridge that applies every command it receives and can drop
 * the answer for chosen commands (the device applied it, the answer never came back).
 */
class CommandAttemptTrackingTest {
    private val result = "bifrost/Bifrost:Line1/RESULT/recipe-edge-cmd"

    /** The bridge: counts applies per (target, value) and answers unless the command is in [dropAnswer]. */
    private inner class Bridge(val fake: FakeMqttTransport = FakeMqttTransport()) {
        val applied = mutableListOf<NcmdCommand>()
        val dropAnswer = mutableSetOf<String>()
        val held = mutableListOf<NcmdResponse>()
        var refuse = false
        init {
            fake.onPublish { _, bytes ->
                val cmd = SpbCodec.decodeCommand(bytes)
                if (cmd.op != "read" && !refuse) applied += cmd
                val resp = NcmdResponse(cmd.cmdId, !refuse, detail = if (refuse) "no-matching-rule" else "ok",
                    value = if (cmd.op == "read") "1400.0" else null, good = if (cmd.op == "read") true else null)
                if (cmd.cmdId in dropAnswer) held += resp
                else fake.deliver(result, SpbCodec.encodeResponse(resp))
            }
        }
        fun deliverLate(cmdId: String) = fake.deliver(result, SpbCodec.encodeResponse(held.single { it.cmdId == cmdId }))
        fun sends() = fake.published.count { !it.first.contains("/QUERY/") }
    }

    private var seq = 0
    private var clock = 1_000_000L
    private fun port(b: Bridge, store: CommandAttemptStore) = SparkplugNcmdApplyPort(
        b.fake, "Bifrost:Line1", "recipe-edge-cmd", deadlineMs = 200, idgen = { "cmd-${++seq}" },
        attempts = store, now = { clock })

    private val a = AttemptKey("ei-A", "stageRecipe", "recipe.rpmSetpoint")
    private val b = AttemptKey("ei-B", "stageRecipe", "recipe.rpmSetpoint")

    @Test fun `an answered write is APPLIED once and a repeat sends nothing (C1)`() {
        val bridge = Bridge(); val store = InMemoryCommandAttemptStore(); val p = port(bridge, store)
        val first = p.write(a, "ns=2;s=Recipe/Rpm", "Double", "1500", "1400.0")
        assertEquals(ApplyState.APPLIED, first.state); assertEquals("cmd-1", first.cmdId)
        val again = p.write(a, "ns=2;s=Recipe/Rpm", "Double", "1500", "1400.0")
        assertEquals(ApplyState.APPLIED, again.state); assertEquals("cmd-1", again.cmdId)
        assertEquals(1, bridge.sends()); assertEquals(1, bridge.applied.size)
    }

    @Test fun `a refusal is REFUSED, and a later run of the step sends a new attempt with a fresh cmdId`() {
        val bridge = Bridge().apply { refuse = true }; val store = InMemoryCommandAttemptStore(); val p = port(bridge, store)
        val r = p.write(a, "ns=2;s=Recipe/Rpm", "Double", "1500", null)
        assertEquals(ApplyState.REFUSED, r.state); assertFalse(r.ok)
        bridge.refuse = false
        val ok = p.write(a, "ns=2;s=Recipe/Rpm", "Double", "1500", null)
        assertEquals(ApplyState.APPLIED, ok.state); assertEquals("cmd-2", ok.cmdId)
        assertEquals(listOf(1, 2), store.all().map { it.attemptNo })
    }

    @Test fun `a publish that fails is REFUSED, not UNCONFIRMED`() {
        val fake = object : MqttTransport {
            override fun publish(topic: String, payload: ByteArray) = throw IllegalStateException("broker down")
            override fun subscribe(topic: String, handler: (ByteArray) -> Unit) {}
            override fun close() {}
        }
        val store = InMemoryCommandAttemptStore()
        val p = SparkplugNcmdApplyPort(fake, "Bifrost:Line1", "recipe-edge-cmd", deadlineMs = 200, attempts = store)
        val r = p.write(a, "ns=2;s=Recipe/Rpm", "Double", "1500", null)
        assertEquals(ApplyState.REFUSED, r.state)
        assertEquals(AttemptState.REFUSED, store.all().single().state)
    }

    // H1-03 at the port: two executions, same target and value; B's answer is lost after the device applied it.
    @Test fun `only the execution whose answer was lost is UNCONFIRMED, and it holds across a restart until resolved`() {
        val bridge = Bridge(); val store = InMemoryCommandAttemptStore()
        val before = port(bridge, store)
        assertEquals(ApplyState.APPLIED, before.write(a, "ns=2;s=Recipe/Rpm", "Double", "1500", "1400.0").state)
        bridge.dropAnswer += "cmd-2"
        val lost = before.write(b, "ns=2;s=Recipe/Rpm", "Double", "1500", "1500.0")
        assertEquals(ApplyState.UNCONFIRMED, lost.state); assertEquals("cmd-2", lost.cmdId)

        // Restart: a new port over the same store. Running B's step again sends nothing (C3).
        clock += 60_000
        val after = port(bridge, store)
        repeat(3) {
            val held = after.write(b, "ns=2;s=Recipe/Rpm", "Double", "1500", "1500.0")
            assertEquals(ApplyState.UNCONFIRMED, held.state); assertEquals("cmd-2", held.cmdId)
        }
        assertEquals(2, bridge.sends()); assertEquals(2, bridge.applied.size)   // each command applied once
        assertEquals(listOf("cmd-2"), store.openUnconfirmed().map { it.cmdId })  // exactly one unconfirmed
        assertEquals(AttemptState.APPLIED, store.latest(a)!!.state)               // A untouched

        // The late answer is evidence (C6); it does not settle the attempt by itself.
        bridge.deliverLate("cmd-2")
        assertEquals(listOf(false), store.lateResponses("cmd-2").map { it.afterResolution })
        assertEquals(ApplyState.UNCONFIRMED, after.write(b, "ns=2;s=Recipe/Rpm", "Double", "1500", "1500.0").state)

        // The operator resolves B as applied (C7): the step goes on without a new send.
        assertTrue(store.resolve(Resolution("cmd-2", "operator-1", clock, ResolutionOutcome.APPLIED, "read-back 1500.0 and late ok", "")))
        val done = after.write(b, "ns=2;s=Recipe/Rpm", "Double", "1500", "1500.0")
        assertEquals(ApplyState.APPLIED, done.state); assertEquals("cmd-2", done.cmdId)
        assertEquals(2, bridge.sends())
        assertTrue(store.openUnconfirmed().isEmpty())

        // A second resolution and an answer after the resolution change nothing.
        assertFalse(store.resolve(Resolution("cmd-2", "operator-2", clock, ResolutionOutcome.NOT_APPLIED, "x", "")))
        bridge.held += NcmdResponse("cmd-2", true, detail = "dup")
        bridge.fake.deliver(result, SpbCodec.encodeResponse(NcmdResponse("cmd-2", true, detail = "dup")))
        assertEquals(listOf(false, true), store.lateResponses("cmd-2").map { it.afterResolution })
    }

    @Test fun `a resolution of NOT_APPLIED lets the step send a new attempt with a fresh cmdId`() {
        val bridge = Bridge().apply { dropAnswer += "cmd-1" }; val store = InMemoryCommandAttemptStore(); val p = port(bridge, store)
        assertEquals(ApplyState.UNCONFIRMED, p.write(b, "ns=2;s=Recipe/Rpm", "Double", "1500", "1400.0").state)
        store.resolve(Resolution("cmd-1", "operator-1", clock, ResolutionOutcome.NOT_APPLIED, "read-back 1400.0", ""))
        val retry = p.write(b, "ns=2;s=Recipe/Rpm", "Double", "1500", "1500.0")
        assertEquals(ApplyState.APPLIED, retry.state); assertEquals("cmd-2", retry.cmdId)
        // The prior captured before the first attempt is kept for compensation.
        assertEquals("1400.0", store.latest(b)!!.prior)
    }

    @Test fun `a SENDING attempt left by a stopped process becomes UNCONFIRMED and is not resent`() {
        val bridge = Bridge(); val store = InMemoryCommandAttemptStore()
        store.insert(Attempt(b, 1, "cmd-old", "write", "ns=2;s=Recipe/Rpm", "1500", true, "1400.0", AttemptState.SENDING, "", clock))
        val p = port(bridge, store)
        // Within its deadline another worker may still be waiting on it: hold, do not send.
        assertEquals(ApplyState.UNCONFIRMED, p.write(b, "ns=2;s=Recipe/Rpm", "Double", "1500", null).state)
        assertEquals(AttemptState.SENDING, store.byCmdId("cmd-old")!!.state)
        clock += 60_000
        val held = p.write(b, "ns=2;s=Recipe/Rpm", "Double", "1500", null)
        assertEquals(ApplyState.UNCONFIRMED, held.state); assertEquals("cmd-old", held.cmdId)
        assertEquals(AttemptState.UNCONFIRMED, store.byCmdId("cmd-old")!!.state)
        assertEquals(0, bridge.sends())
    }

    @Test fun `a call follows the same rule as a write (C2)`() {
        val bridge = Bridge().apply { dropAnswer += "cmd-1" }; val store = InMemoryCommandAttemptStore(); val p = port(bridge, store)
        val key = AttemptKey("ei-B", "applyPLC", "activate")
        val lost = p.call(key, "ns=2;s=Recipe/ApplyRecipe", "ns=2;s=Recipe/ApplyDone", 100, DoneClearMode.ON_RELEASE)
        assertEquals(ApplyState.UNCONFIRMED, lost.state)
        assertEquals(ApplyState.UNCONFIRMED, p.call(key, "ns=2;s=Recipe/ApplyRecipe", "ns=2;s=Recipe/ApplyDone", 100, DoneClearMode.ON_RELEASE).state)
        assertEquals(1, bridge.sends()); assertEquals("call", bridge.applied.single().op)
    }

    // Two workers: each hears every answer, as with two subscriptions to the one RESULT topic.
    private inner class Two(val store: InMemoryCommandAttemptStore = InMemoryCommandAttemptStore()) {
        val sent = mutableListOf<String>()
        var answered = true
        private val fakes = List(2) { FakeMqttTransport() }
        val ports = fakes.map { f ->
            f.onPublish { _, bytes -> SpbCodec.decodeCommand(bytes).cmdId.let { sent += it; if (answered) answer(it) } }
            SparkplugNcmdApplyPort(f, "Bifrost:Line1", "recipe-edge-cmd", deadlineMs = 200, idgen = { "cmd-${++seq}" }, attempts = store, now = { clock })
        }
        fun answer(cmdId: String, ok: Boolean = true) =
            fakes.reversed().forEach { it.deliver(result, SpbCodec.encodeResponse(NcmdResponse(cmdId, ok, detail = "ok"))) }
        fun write(worker: Int) = ports[worker].write(a, "ns=2;s=Recipe/Rpm", "Double", "1500", "1400.0")
    }

    @Test fun `an answer another worker waits for is not a late one`() {
        val two = Two()
        assertEquals(ApplyState.APPLIED, two.write(0).state)
        assertEquals(AttemptState.APPLIED, two.store.byCmdId("cmd-1")!!.state)
        assertTrue(two.store.lateResponses("cmd-1").isEmpty())
        assertEquals(ApplyState.APPLIED, two.write(1).state)      // the step runs again on the other worker
        assertEquals(listOf("cmd-1"), two.sent)
    }

    @Test fun `an answer to a command of a worker that stopped settles the attempt`() {
        for ((ok, state) in listOf(true to AttemptState.APPLIED, false to AttemptState.REFUSED)) {
            val two = Two()
            two.store.insert(Attempt(a, 1, "cmd-old", "write", "ns=2;s=Recipe/Rpm", "1500", true, "1400.0", AttemptState.SENDING, "", clock))
            assertEquals(ApplyState.UNCONFIRMED, two.write(1).state)   // still waited for, as far as the other worker can know
            two.answer("cmd-old", ok)
            assertEquals(state, two.store.byCmdId("cmd-old")!!.state)
            assertTrue(two.store.lateResponses("cmd-old").isEmpty()); assertTrue(two.sent.isEmpty())
        }
    }

    @Test fun `an answer that says otherwise than the attempt is kept`() {
        val two = Two()
        two.store.insert(Attempt(a, 1, "cmd-old", "write", "ns=2;s=Recipe/Rpm", "1500", true, "1400.0", AttemptState.REFUSED, "not sent: broker gone", clock))
        two.answer("cmd-old", ok = true)
        assertEquals(AttemptState.REFUSED, two.store.byCmdId("cmd-old")!!.state)
        assertEquals(listOf(true), two.store.lateResponses("cmd-old").map { it.ok })
    }

    @Test fun `a late answer that every worker hears is recorded once`() {
        val two = Two().apply { answered = false }
        assertEquals(ApplyState.UNCONFIRMED, two.write(0).state)
        two.answer("cmd-1")
        assertEquals(listOf(false), two.store.lateResponses("cmd-1").map { it.afterResolution })
        assertEquals(ApplyState.UNCONFIRMED, two.write(1).state)       // it stays held until a person resolves it
        assertEquals(listOf("cmd-1"), two.sent)
    }

    @Test fun `an untracked write that gets no answer is UNCONFIRMED, and stores nothing`() {
        val bridge = Bridge().apply { dropAnswer += "cmd-1" }; val store = InMemoryCommandAttemptStore()
        val out = port(bridge, store).write("ns=2;s=Recipe/Rpm", "Double", "1500")
        assertEquals(ApplyState.UNCONFIRMED, out.state); assertFalse(out.ok)
        assertTrue(store.all().isEmpty())
        bridge.deliverLate("cmd-1")   // a late answer to an untracked command is dropped
        assertTrue(store.lateResponses("cmd-1").isEmpty())
        assertNull(store.byCmdId("cmd-1"))
    }
}
