package yggdrasil.hermod.opcua.ncmd

import java.nio.file.Files
import java.security.KeyFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import kotlin.test.*

/**
 * Pins Hermod's signer to the command-signature contract Heimdall verifies.
 *
 * The expected signatures were produced by Bifrost's own signer (`CommandEnvelope.sign` at bifrost
 * 9b9aa3f) with the test key below. Ed25519 signatures are deterministic, so Hermod's independent
 * implementation must reproduce them byte for byte. The key is a test key built at run time from
 * the seed bytes 1..32; it guards nothing.
 */
class CommandSignerTest {
    private val testKeyB64 = TestKeys.seededPkcs8B64()
    private val signer = CommandSigner("hermod-worker",
        KeyFactory.getInstance("Ed25519").generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(testKeyB64))))

    @Test fun `a Double write signature matches the Bifrost vector`() {
        assertEquals(
            "Uk1qzNxwsNZT5Qvo3z/J5KNWLW43vic9ITzTM39AWTz0q8JbMxdZnE9MwB8q2V6BYSfNNdRbZT8VZxMGWwaaDQ==",
            signer.sign("Bifrost:Line1", "recipe-edge", "cmd-0001", "ns=2;s=Recipe/Rpm", 1500.0, "Double"))
    }

    @Test fun `a Boolean call signature matches the Bifrost vector`() {
        assertEquals(
            "9bfPYqF+yCWEjIyNnJwEiooNhXOeKSX5JewsS874u/hpOWr5nXFjqj8Y+0wtcfEFfHByeUYZifvBi1quU+/bDA==",
            signer.sign("Bifrost:Line1", "recipe-edge", "cmd-0002", "ns=2;s=Recipe/Activate", true, "Boolean"))
    }

    @Test fun `a null value uses the null sentinel, as the Bifrost vector does`() {
        assertEquals(
            "G+PfmPETGUM1iae1XYD8Rms8J4AuZ7pgGm5CqF83B+vzmYXVNDsB29m5rIuyv06iBd66f82xx2S+IBhKrR8PDQ==",
            signer.sign("Bifrost:Line1", "recipe-edge", "cmd-0003", "ns=2;s=Recipe/Rpm", null, "Double"))
        assertEquals("471f451f631f6e1f006e756c6c001f446f75626c65",
            CommandSigner.preimage("G", "E", "c", "n", null, "Double").toByteArray().joinToString("") { "%02x".format(it) })
    }

    @Test fun `fromEnv returns null when neither variable is set`() {
        assertNull(CommandSigner.fromEnv { null })
    }

    @Test fun `fromEnv refuses half a configuration`() {
        val e = assertFailsWith<IllegalStateException> {
            CommandSigner.fromEnv { if (it == CommandSigner.PRINCIPAL_ENV) "hermod-worker" else null }
        }
        assertTrue(e.message!!.contains(CommandSigner.KEY_FILE_ENV))
    }

    @Test fun `fromEnv reads a base64 PKCS8 key file`() {
        val f = Files.createTempFile("hermod-key", ".b64")
        try {
            Files.writeString(f, testKeyB64 + "\n")
            val env = mapOf(CommandSigner.PRINCIPAL_ENV to "hermod-worker", CommandSigner.KEY_FILE_ENV to f.toString())
            val s = assertNotNull(CommandSigner.fromEnv { env[it] })
            assertEquals("hermod-worker", s.principal)
            assertEquals(signer.sign("G", "E", "c", "n", 1.0, "Double"), s.sign("G", "E", "c", "n", 1.0, "Double"))
        } finally {
            Files.deleteIfExists(f)
        }
    }
}
