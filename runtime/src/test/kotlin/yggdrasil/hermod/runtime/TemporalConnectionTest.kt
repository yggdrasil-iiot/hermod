package yggdrasil.hermod.runtime

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TemporalConnectionTest {
    @Test fun `without an address it is the local default of the SDK`() {
        for (unset in listOf(null, "", "  ")) assertEquals("127.0.0.1:7233", TemporalConnection.options(unset).target)
    }

    @Test fun `the address names another host`() {
        assertEquals("temporal.hermod.svc:7233", TemporalConnection.options(" temporal.hermod.svc:7233 ").target)
    }

    @Test fun `an address without a host or a port is refused`() {
        for (wrong in listOf("temporal", ":7233", "temporal:", "temporal:grpc", "temporal:0"))
            assertFailsWith<IllegalArgumentException>(wrong) { TemporalConnection.options(wrong) }
    }
}
