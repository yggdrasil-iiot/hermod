package yggdrasil.hermod.authoring

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RequireAttestationEnvTest {

    @Test
    fun `unset or blank takes the default`() {
        assertEquals(CanonicalConfig.REQUIRE_BY_DEFAULT, CanonicalConfig.requireAttestation(null))
        assertEquals(CanonicalConfig.REQUIRE_BY_DEFAULT, CanonicalConfig.requireAttestation(""))
        assertEquals(CanonicalConfig.REQUIRE_BY_DEFAULT, CanonicalConfig.requireAttestation("  "))
    }

    @Test
    fun `true, on and 1 require, in any case and with spaces`() {
        for (v in listOf("true", "on", "1", "TRUE", " On ")) assertEquals(true, CanonicalConfig.requireAttestation(v), v)
    }

    @Test
    fun `false, off and 0 allow, in any case and with spaces`() {
        for (v in listOf("false", "off", "0", "FALSE", " Off ")) assertEquals(false, CanonicalConfig.requireAttestation(v), v)
    }

    @Test
    fun `any other value fails instead of picking a mode`() {
        for (v in listOf("yes", "no", "ture", "2", "enabled")) {
            val e = assertFailsWith<IllegalArgumentException>(v) { CanonicalConfig.requireAttestation(v) }
            assertTrue(e.message!!.contains("'$v'"), e.message)
        }
    }
}
