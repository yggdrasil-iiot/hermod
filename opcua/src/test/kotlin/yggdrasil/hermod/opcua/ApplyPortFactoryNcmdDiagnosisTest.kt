package yggdrasil.hermod.opcua

import yggdrasil.hermod.opcua.ncmd.TestKeys
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** H1-01: the NCMD settings are checked at worker start, before any MQTT connection. */
class ApplyPortFactoryNcmdDiagnosisTest {
    private val keyFile: String = java.io.File.createTempFile("hermod-cmd", ".key").apply {
        deleteOnExit(); writeText(TestKeys.seededPkcs8B64())
    }.absolutePath

    private fun env(vararg kv: Pair<String, String>): (String) -> String? = mapOf(*kv)::get

    @Test fun `only the principal or only the key file stops the worker`() {
        assertFailsWith<IllegalStateException> { ApplyPortFactory.diagnoseNcmd("w", env("HERMOD_COMMAND_PRINCIPAL" to "recipe-writer")) }
        assertFailsWith<IllegalStateException> { ApplyPortFactory.diagnoseNcmd("w", env("HERMOD_COMMAND_KEY_FILE" to keyFile)) }
    }

    @Test fun `neither set stops the worker only in the signed profile`() {
        assertTrue(ApplyPortFactory.diagnoseNcmd("w", env()).contains("unsigned"))
        assertFailsWith<IllegalStateException> { ApplyPortFactory.diagnoseNcmd("w", env("HERMOD_REQUIRE_SIGNED_COMMANDS" to "true")) }
    }

    @Test fun `both set names the target and principal, never the key`() {
        val line = ApplyPortFactory.diagnoseNcmd("w", env(
            "HERMOD_COMMAND_PRINCIPAL" to "recipe-writer", "HERMOD_COMMAND_KEY_FILE" to keyFile,
            "HERMOD_REQUIRE_SIGNED_COMMANDS" to "1", "HERMOD_SPB_EDGE" to "recipe-edge-cmd"))
        assertTrue(line.contains("spBv1.0/Bifrost:Line1/NCMD/recipe-edge-cmd"))
        assertTrue(line.contains("signed as recipe-writer (required)"))
        assertFalse(line.contains(keyFile))
    }
}
