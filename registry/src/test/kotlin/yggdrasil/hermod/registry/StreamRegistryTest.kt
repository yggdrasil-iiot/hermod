package yggdrasil.hermod.registry

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class StreamRegistryTest {
    private val one = """{"version":1,"streams":[{"streamId":"line-1","group":"hermod","edge":"recipe-edge","equipmentRef":"press-1"}]}"""

    @Test fun `one stream parses`() {
        assertEquals(StreamEntry("line-1", "hermod", "recipe-edge", "press-1"), StreamRegistry.parse(one))
    }

    @Test fun `v1 refuses zero or two streams, another version, blanks and unknown fields`() {
        assertFailsWith<IllegalArgumentException> { StreamRegistry.parse("""{"version":1,"streams":[]}""") }
        assertFailsWith<IllegalArgumentException> {
            StreamRegistry.parse(one.replace("]}", """,{"streamId":"b","group":"g","edge":"e","equipmentRef":"x"}]}"""))
        }
        assertFailsWith<IllegalArgumentException> { StreamRegistry.parse(one.replace("\"version\":1", "\"version\":2")) }
        assertFailsWith<IllegalArgumentException> { StreamRegistry.parse(one.replace("\"line-1\"", "\" \"")) }
        assertFailsWith<IllegalArgumentException> { StreamRegistry.parse(one.replace("\"press-1\"", "\"press-1\",\"extra\":1")) }
    }

    @Test fun `unset means no stream, a missing file stops startup`() {
        assertNull(StreamRegistry.fromEnv { null })
        assertFailsWith<IllegalArgumentException> { StreamRegistry.fromEnv { "does/not/exist.json" } }
    }
}
