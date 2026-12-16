package yggdrasil.hermod.opcua.emit

import org.eclipse.tahu.message.SparkplugBPayloadDecoder
import org.eclipse.tahu.message.model.Metric
import org.eclipse.tahu.message.model.MetricDataType
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** R01 D7: the ledger fields as Sparkplug metrics, with the names and types the contract lists. */
class SpbNodeCodecR01Test {
    private fun decode(b: ByteArray): Map<String, Metric> =
        SparkplugBPayloadDecoder().buildFromByteArray(b, null).metrics.associateBy { it.name }

    private val types = mapOf(
        "Governance/Stream" to MetricDataType.String,
        "Governance/EventId" to MetricDataType.String,
        "Governance/ExecutionInstanceId" to MetricDataType.String,
        "Governance/RunGeneration" to MetricDataType.Int64,
        "Governance/EventSequence" to MetricDataType.Int32,
        "Governance/Position" to MetricDataType.Int64,
        "Governance/SchemaVersion" to MetricDataType.Int32,
    )

    private val ev = GovernanceEvent(
        "CONFIRMED", "wf-1", "ot-recipe-stage-activate:1", "conductor", "COMPLETED", "NONE", 1234L,
        listOf(GovernedNode("recipe.rpmSetpoint", 1450.0, "CONFIRMED", "ns=2;s=Recipe/Rpm")),
        schemaVersion = 2, stream = "line-1", eventId = "0b6f1c1e-0000-4000-8000-000000000001",
        executionInstanceId = "9a1d2c3b-0000-4000-8000-000000000002", runGeneration = 128L, eventSequence = 2, position = 1281L,
    )

    @Test fun `NBIRTH declares every R01 metric with its contract type and no value`() {
        val m = decode(SpbNodeCodec.encodeNbirth(emptyList(), bdSeq = 0L))
        for ((name, type) in types) {
            val metric = m[name] ?: error("NBIRTH does not declare $name")
            assertEquals(type, metric.dataType, name)
            assertTrue(metric.value == null, "$name has no value at birth")
        }
    }

    @Test fun `NDATA carries the event's ledger fields with the contract types`() {
        val m = decode(SpbNodeCodec.encodeNdata(ev, seq = 3L))
        assertEquals(types, types.keys.associateWith { m[it]!!.dataType })
        assertEquals("line-1", m["Governance/Stream"]!!.value)
        assertEquals(ev.eventId, m["Governance/EventId"]!!.value)
        assertEquals(ev.executionInstanceId, m["Governance/ExecutionInstanceId"]!!.value)
        assertEquals(128L, (m["Governance/RunGeneration"]!!.value as Number).toLong())
        assertEquals(2, (m["Governance/EventSequence"]!!.value as Number).toInt())
        assertEquals(1281L, (m["Governance/Position"]!!.value as Number).toLong())
        assertEquals(2, (m["Governance/SchemaVersion"]!!.value as Number).toInt())
        // existing metrics keep their names and values
        assertEquals("wf-1", m["Governance/LastRunId"]!!.value)
        assertEquals(1234L, (m["Governance/LastEventTimestamp"]!!.value as Number).toLong())
        assertEquals(1450.0, m["Setpoint/recipe.rpmSetpoint"]!!.value)
    }

    @Test fun `a field the event does not carry goes out as a null metric, not a made-up value`() {
        val m = decode(SpbNodeCodec.encodeNdata(ev.copy(stream = null, runGeneration = null), seq = 4L))
        assertTrue(m["Governance/Stream"]!!.value == null)
        assertTrue(m["Governance/RunGeneration"]!!.value == null)
        assertEquals(MetricDataType.Int64, m["Governance/RunGeneration"]!!.dataType)
        assertEquals(1281L, (m["Governance/Position"]!!.value as Number).toLong())
    }

    @Test fun `an event built before R01 sends every R01 metric as null`() {
        val legacy = GovernanceEvent("CONFIRMED", "wf-0", "wf:1", "temporal", "COMPLETED", "NONE", 1L, emptyList())
        val m = decode(SpbNodeCodec.encodeNdata(legacy, seq = 1L))
        for (name in types.keys) assertTrue(m[name]!!.value == null, name)
    }
}
