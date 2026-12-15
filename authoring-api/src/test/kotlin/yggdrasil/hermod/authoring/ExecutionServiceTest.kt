package yggdrasil.hermod.authoring

import org.mockito.ArgumentMatchers
import org.mockito.BDDMockito.given
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import yggdrasil.hermod.authoring.ExecutionService.Outcome
import yggdrasil.hermod.registry.ExecutionLedger.State
import yggdrasil.hermod.registry.RunStore
import yggdrasil.hermod.runtime.EnginePort
import yggdrasil.hermod.runtime.RetryRefused
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

@Suppress("UNCHECKED_CAST") private fun <T> anyArg(): T = ArgumentMatchers.any<T>() as T

/** R01 D3-D5 and D10 decisions of [ExecutionService] over an in-memory ledger and mocked engines. */
class ExecutionServiceTest {
    private val temporal: EnginePort = mock(EnginePort::class.java)
    private val conductor: EnginePort = mock(EnginePort::class.java)
    private val runStore: RunStore = mock(RunStore::class.java)
    private val ledger = FakeExecutionLedger(streamId = "line-1")
    private val svc = ExecutionService(ledger, runStore,
        EngineRouter(mapOf("temporal" to lazyOf(temporal), "conductor" to lazyOf(conductor))))

    init {
        given(conductor.retryStartsNewExecution).willReturn(true)
        given(runStore.engineOf("wf-1")).willReturn("conductor")
        given(runStore.engineOf("t-1")).willReturn("temporal")
    }

    private fun startTemporal(key: String, runId: String) =
        svc.start(key, "RUN", "w@1", "temporal", runId, "w@1") { runId }

    private fun conductorRun(instance: String?) =
        RunStore.Row("wf-1", "w", "1", "{}", 1L, "conductor", executionInstanceId = instance)

    @Test fun `a start while another execution of the stream is active is busy (D3)`() {
        val a = assertIs<Outcome.Started>(startTemporal("k1", "t-1"))
        given(temporal.queryStatus("t-1")).willReturn("WORKFLOW_EXECUTION_STATUS_RUNNING")
        val busy = assertIs<Outcome.Busy>(startTemporal("k2", "t-2"))
        assertEquals(a.executionInstanceId, busy.activeExecutionInstanceId)
        assertEquals(409, ExecutionService.refusal(busy).statusCode.value())
    }

    @Test fun `an active execution the engine already reports terminal is ended and the start goes ahead`() {
        val a = assertIs<Outcome.Started>(startTemporal("k1", "t-1"))
        given(temporal.queryStatus("t-1")).willReturn("WORKFLOW_EXECUTION_STATUS_COMPLETED")
        val b = assertIs<Outcome.Started>(startTemporal("k2", "t-2"))
        assertEquals(State.ENDED, ledger.get(a.executionInstanceId)!!.state)
        assertEquals(2L, b.runGeneration)
    }

    @Test fun `a start whose engine call throws frees the key and the stream`() {
        assertFailsWith<IllegalStateException> {
            svc.start("k1", "RUN", "w@1", "temporal", "t-1", "w@1") { error("engine down") }
        }
        assertNull(ledger.activeInStream())
        assertIs<Outcome.Started>(startTemporal("k1", "t-1"))
    }

    @Test fun `a start left pending is in progress, then recovered by the same key without a second start`() {
        val issued = ledger.claimStart("k1", "RUN", "w@1", "t-1")   // the process died before the engine answered
        val id = (issued as yggdrasil.hermod.registry.ExecutionLedger.Claim.Issued).instance.id
        var launches = 0
        assertIs<Outcome.InProgress>(svc.start("k1", "RUN", "w@1", "temporal", "t-1", "w@1") { launches++; "t-1" })
        ledger.age(id, 60_000)
        given(temporal.findStarted("t-1", "w@1", id)).willReturn("t-1")   // the engine has it
        val s = assertIs<Outcome.Started>(svc.start("k1", "RUN", "w@1", "temporal", "t-1", "w@1") { launches++; "t-1" })
        assertEquals(id, s.executionInstanceId)
        assertEquals(0, launches)
        assertEquals(State.ACTIVE, ledger.get(id)!!.state)
    }

    // H2-03: the same request id twice gives one instance B and one rerunWorkflow; B carries its own id, not A's.
    @Test fun `a full re-run is sent once per key and carries the new instance (D4, D10)`() {
        given(runStore.get("wf-1")).willReturn(conductorRun("ei-a"))
        given(conductor.queryStatus("wf-1")).willReturn("FAILED")
        val first = assertIs<Outcome.Started>(svc.retry("r1", "wf-1", ""))
        val again = assertIs<Outcome.Started>(svc.retry("r1", "wf-1", ""))
        assertEquals(first.executionInstanceId, again.executionInstanceId)
        verify(conductor, times(1)).rerun("wf-1", first.executionInstanceId)
        verify(conductor, never()).signalRetry(anyArg(), anyArg())
        assertEquals("ei-a", ledger.get(first.executionInstanceId)!!.previousInstanceId)
        verify(runStore).setExecutionInstance("wf-1", first.executionInstanceId)
        verify(runStore).clearArchive("wf-1")
    }

    @Test fun `a re-run of a run that is not terminal is refused before anything is issued`() {
        given(runStore.get("wf-1")).willReturn(conductorRun("ei-a"))
        given(conductor.queryStatus("wf-1")).willReturn("RUNNING")
        assertEquals(Outcome.NotTerminal, svc.retry("r1", "wf-1", ""))
        assertEquals(0, ledger.instances.size)
        verify(conductor, never()).rerun(anyArg(), anyArg())
    }

    // H2-03: a missing or stale id at send time stops rerunWorkflow and records the reason.
    @Test fun `a re-run the engine refuses is recorded as REFUSED and stays refused for the same key`() {
        given(runStore.get("wf-1")).willReturn(conductorRun("ei-a"))
        given(conductor.queryStatus("wf-1")).willReturn("FAILED")
        org.mockito.BDDMockito.willThrow(RetryRefused("re-run would reuse the earlier execution's id")).given(conductor).rerun(anyArg(), anyArg())
        val r = assertIs<Outcome.Refused>(svc.retry("r1", "wf-1", ""))
        assertEquals(State.REFUSED, ledger.get(r.executionInstanceId)!!.state)
        assertEquals("re-run would reuse the earlier execution's id", ledger.get(r.executionInstanceId)!!.refusal)
        assertIs<Outcome.Refused>(svc.retry("r1", "wf-1", ""))
        verify(conductor, times(1)).rerun(anyArg(), anyArg())
        verify(runStore, never()).setExecutionInstance(anyArg(), anyArg())
    }

    @Test fun `a re-run whose answer was lost is adopted when the run already carries the new id`() {
        given(runStore.get("wf-1")).willReturn(conductorRun("ei-a"))
        given(conductor.queryStatus("wf-1")).willReturn("FAILED")
        org.mockito.BDDMockito.willThrow(RuntimeException("connection reset")).given(conductor).rerun(anyArg(), anyArg())
        assertFailsWith<RuntimeException> { svc.retry("r1", "wf-1", "") }
        val b = ledger.instances.values.single { it.previousInstanceId == "ei-a" }
        assertEquals(State.PENDING_START, b.state)                       // unknown whether it was sent: kept
        assertIs<Outcome.InProgress>(svc.retry("r1", "wf-1", ""))      // too recent to decide
        ledger.age(b.id, 60_000)
        given(conductor.findStarted("wf-1", "w@1", b.id)).willReturn("wf-1")
        assertIs<Outcome.Started>(svc.retry("r1", "wf-1", ""))
        assertEquals(State.ACTIVE, ledger.get(b.id)!!.state)
        verify(conductor, times(1)).rerun(anyArg(), anyArg())           // not sent a second time
    }

    @Test fun `a resume links the key to the run's instance and issues nothing (D4)`() {
        given(runStore.get("t-1")).willReturn(RunStore.Row("t-1", "w", "1", "{}", 1L, "temporal", executionInstanceId = "ei-1"))
        val s = assertIs<Outcome.Started>(svc.retry("r1", "t-1", "sink"))
        assertEquals("ei-1", s.executionInstanceId)
        assertEquals(0, ledger.instances.size)
        verify(temporal).signalRetry("t-1", "sink")
    }

    @Test fun `a retry key reused for another run is refused with 422`() {
        given(runStore.get("t-1")).willReturn(RunStore.Row("t-1", "w", "1", "{}", 1L, "temporal", executionInstanceId = "ei-1"))
        given(runStore.get("t-2")).willReturn(RunStore.Row("t-2", "w", "1", "{}", 1L, "temporal", executionInstanceId = "ei-2"))
        svc.retry("r1", "t-1", "sink")
        val o = assertIs<Outcome.KeyReused>(svc.retry("r1", "t-2", "sink"))
        assertEquals(422, ExecutionService.refusal(o).statusCode.value())
    }
}
