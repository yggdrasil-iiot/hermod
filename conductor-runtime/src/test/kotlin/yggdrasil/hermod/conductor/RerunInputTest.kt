package yggdrasil.hermod.conductor

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** R01 D10: what a full re-run sends, and when it sends nothing. */
class RerunInputTest {
    private val original = mapOf("rows" to emptyList<Any?>(), "workflowId" to "", "_failAtBlockId" to "sink",
        "_slowMs" to "5", "batch" to "b-7", CompLedger.INPUT_KEY to "ei-A")

    @Test fun `the re-run keeps business input, drops test hooks and carries the new instance`() {
        assertEquals(
            mapOf("rows" to emptyList<Any?>(), "workflowId" to "", "batch" to "b-7", CompLedger.INPUT_KEY to "ei-B"),
            rerunInput(original, "ei-B"))
    }

    @Test fun `a missing new id refuses the re-run`() {
        assertFailsWith<RerunRefused> { rerunInput(original, "") }
        assertFailsWith<RerunRefused> { rerunInput(original, "  ") }
    }

    @Test fun `the earlier execution's id refuses the re-run`() {
        assertFailsWith<RerunRefused> { rerunInput(original, "ei-A") }
    }

    @Test fun `a run started before R01 takes the new id`() {
        assertEquals("ei-B", rerunInput(original - CompLedger.INPUT_KEY, "ei-B")[CompLedger.INPUT_KEY])
    }
}
