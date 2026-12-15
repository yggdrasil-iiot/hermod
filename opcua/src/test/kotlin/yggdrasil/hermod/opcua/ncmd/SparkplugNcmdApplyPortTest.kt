package yggdrasil.hermod.opcua.ncmd
import yggdrasil.hermod.sdk.DoneClearMode
import kotlin.test.*
class SparkplugNcmdApplyPortTest {
    private fun portWith(fake: FakeMqttTransport) =
        SparkplugNcmdApplyPort(fake, "Bifrost:Line1", "recipe-edge-cmd", deadlineMs = 2000, idgen = { "fixed-1" })

    @Test fun `write completes on the matching cmdId response`() {
        val fake = FakeMqttTransport()
        fake.onPublish { topic, bytes ->                       // echo a success response for the same cmdId
            val cmd = SpbCodec.decodeCommand(bytes)
            fake.deliver("bifrost/Bifrost:Line1/RESULT/recipe-edge-cmd",
                SpbCodec.encodeResponse(NcmdResponse(cmd.cmdId, true, detail="ok")))
        }
        val out = portWith(fake).write("ns=2;s=Recipe/Rpm", "Double", "1500")
        assertTrue(out.ok); assertEquals("ok", out.detail)
    }
    @Test fun `write times out when no response arrives`() {
        val fake = FakeMqttTransport()                          // no auto-response
        val out = SparkplugNcmdApplyPort(fake, "Bifrost:Line1", "recipe-edge-cmd", deadlineMs = 300)
            .write("ns=2;s=Recipe/Rpm", "Double", "1500")
        assertFalse(out.ok); assertTrue(out.detail.contains("timeout"))
    }
    @Test fun `a response for an unknown cmdId is dropped`() {
        val fake = FakeMqttTransport()
        val port = SparkplugNcmdApplyPort(fake, "Bifrost:Line1", "recipe-edge-cmd", deadlineMs = 300)
        // deliver a stray response BEFORE any request — must not crash
        fake.deliver("bifrost/Bifrost:Line1/RESULT/recipe-edge-cmd",
            SpbCodec.encodeResponse(NcmdResponse("nobody", true)))
        val out = port.write("ns=2;s=Recipe/Rpm","Double","1500")   // still times out
        assertFalse(out.ok)
    }
    @Test fun `read returns value+good from the response`() {
        val fake = FakeMqttTransport()
        fake.onPublish { _, bytes ->
            val cmd = SpbCodec.decodeCommand(bytes)
            fake.deliver("bifrost/Bifrost:Line1/RESULT/recipe-edge-cmd",
                SpbCodec.encodeResponse(NcmdResponse(cmd.cmdId, true, value="1500.0", good=true)))
        }
        val r = portWith(fake).read("ns=2;s=Recipe/Rpm")
        assertEquals("1500.0", r.value); assertTrue(r.good)
    }
    @Test fun `call fails closed and publishes nothing for a non-ON_RELEASE doneClear`() {
        val fake = FakeMqttTransport()
        val out = portWith(fake).call(
            "ns=2;s=Recipe/ApplyRecipe", "ns=2;s=Recipe/ApplyDone", 1000,
            DoneClearMode.EXPLICIT_RESET)
        assertFalse(out.ok)
        assertTrue(out.detail.contains("not implemented in the NCMD apply path"), "detail was: ${out.detail}")
        assertTrue(fake.published.isEmpty(), "must not publish any NCMD when failing closed")
    }

    @Test fun `call on ON_RELEASE publishes one call command and completes on the matching response`() {
        val fake = FakeMqttTransport()
        fake.onPublish { topic, bytes ->                       // echo a success response for the same cmdId
            val cmd = SpbCodec.decodeCommand(bytes)
            assertEquals("call", cmd.op)                       // it is the activate command
            fake.deliver("bifrost/Bifrost:Line1/RESULT/recipe-edge-cmd",
                SpbCodec.encodeResponse(NcmdResponse(cmd.cmdId, true, detail = "rising-edge confirmed")))
        }
        val out = portWith(fake).call(
            "ns=2;s=Recipe/ApplyRecipe", "ns=2;s=Recipe/ApplyDone", 1000,
            DoneClearMode.ON_RELEASE)
        assertTrue(out.ok, "detail was: ${out.detail}")
        assertEquals(1, fake.published.size)                   // exactly one publish (the call)
    }

    // ---- signed commands (Heimdall REQUIRE_SIGNED_COMMAND) ----

    private val testSigner = CommandSigner("hermod-worker",
        java.security.KeyFactory.getInstance("Ed25519").generatePrivate(java.security.spec.PKCS8EncodedKeySpec(
            java.util.Base64.getDecoder().decode(TestKeys.seededPkcs8B64()))))

    private fun signedPort(fake: FakeMqttTransport) = SparkplugNcmdApplyPort(
        fake, "Bifrost:Line1", "recipe-edge", deadlineMs = 2000, idgen = { "fixed-1" }, signer = testSigner)

    private fun echoOk(fake: FakeMqttTransport) = fake.onPublish { _, bytes ->
        val cmd = SpbCodec.decodeCommand(bytes)
        fake.deliver("bifrost/Bifrost:Line1/RESULT/recipe-edge", SpbCodec.encodeResponse(NcmdResponse(cmd.cmdId, true)))
    }

    @Test fun `a signed write carries sub and a signature over the decoded command`() {
        val fake = FakeMqttTransport(); echoOk(fake)
        assertTrue(signedPort(fake).write("ns=2;s=Recipe/Rpm", "Double", "1500").ok)
        val cmd = SpbCodec.decodeCommand(fake.lastPublished("spBv1.0/Bifrost:Line1/NCMD/recipe-edge")!!)
        assertEquals("hermod-worker", cmd.sub)
        // The edge verifies against what it decodes, so sign the decoded fields and compare.
        assertEquals(testSigner.sign("Bifrost:Line1", "recipe-edge", cmd.cmdId, cmd.name, cmd.value, cmd.type), cmd.sig)
        assertEquals(1500.0, cmd.value)
    }

    @Test fun `a signed call carries sub and sig`() {
        val fake = FakeMqttTransport(); echoOk(fake)
        assertTrue(signedPort(fake).call("ns=2;s=Recipe/ApplyRecipe", "ns=2;s=Recipe/ApplyDone", 1000,
            DoneClearMode.ON_RELEASE).ok)
        val cmd = SpbCodec.decodeCommand(fake.lastPublished("spBv1.0/Bifrost:Line1/NCMD/recipe-edge")!!)
        assertEquals("hermod-worker", cmd.sub)
        assertEquals(testSigner.sign("Bifrost:Line1", "recipe-edge", cmd.cmdId, cmd.name, true, "Boolean"), cmd.sig)
    }

    @Test fun `a read stays unsigned`() {
        val fake = FakeMqttTransport(); echoOk(fake)
        signedPort(fake).read("ns=2;s=Recipe/Rpm")
        val cmd = SpbCodec.decodeCommand(fake.lastPublished("bifrost/Bifrost:Line1/QUERY/recipe-edge")!!)
        assertNull(cmd.sub); assertNull(cmd.sig)
    }

    @Test fun `without a signer commands carry no sub or sig`() {
        val fake = FakeMqttTransport(); echoOk(fake)
        SparkplugNcmdApplyPort(fake, "Bifrost:Line1", "recipe-edge", deadlineMs = 2000).write("ns=2;s=Recipe/Rpm", "Double", "1500")
        val cmd = SpbCodec.decodeCommand(fake.lastPublished("spBv1.0/Bifrost:Line1/NCMD/recipe-edge")!!)
        assertNull(cmd.sub); assertNull(cmd.sig)
    }
}
