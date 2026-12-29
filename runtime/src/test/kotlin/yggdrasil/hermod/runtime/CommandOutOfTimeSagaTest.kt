package yggdrasil.hermod.runtime

import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowOptions
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.testing.TestWorkflowExtension
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.RegisterExtension
import yggdrasil.hermod.core.WorkflowDef
import yggdrasil.hermod.core.WorkflowStep
import yggdrasil.hermod.sdk.BlockInput
import yggdrasil.hermod.sdk.BlockOutput
import yggdrasil.hermod.sdk.CompensationAction
import yggdrasil.hermod.sdk.RAN_OUT_OF_TIME
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * R02 C2 and C3 when a worker stops in the middle of a step: a command step runs again and is told so, another step fails
 * as before. The first run of [stalls] never answers in its time.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CommandOutOfTimeSagaTest {
    private class Stalling : BlockActivities {
        @Volatile var stalls = ""
        @Volatile var times = 1
        val seen = CopyOnWriteArrayList<Pair<String, Boolean>>()
        override fun forward(blockId: String, version: String, input: BlockInput): BlockOutput {
            seen += blockId to (RAN_OUT_OF_TIME in input.params)
            if (blockId == stalls && seen.count { it.first == blockId } <= times) Thread.sleep(STEP_MS * 2)
            return BlockOutput(rows = input.rows)
        }
        override fun compensate(blockId: String, version: String, boundState: Map<String, String>, runId: String) =
            CompensationAction("NOOP", "nothing to put back")
    }
    private val activities = Stalling()

    @JvmField @RegisterExtension
    val testEnv: TestWorkflowExtension = TestWorkflowExtension.newBuilder()
        .setWorkflowTypes(SagaWorkflowImpl::class.java)
        .setActivityImplementations(activities)
        .setWorkflowClientOptions(DataConverterSupport.clientOptions())
        .build()

    @BeforeAll fun bind() {
        val plan = RuntimeAssembly.planFor(WorkflowDef("stall", listOf(
            WorkflowStep("transform.map", "1.0.0", id = "map"),
            WorkflowStep("opcua.write", "1.0.0", id = "stage", wiring = mapOf("rows" to "map.rows")),
        )))
        BoundWorkflow.bind("stall", plan.copy(nodes = plan.nodes.map { it.copy(contract = it.contract.copy(timeoutMs = STEP_MS, retry = it.contract.retry.copy(maxAttempts = 1))) }))
    }

    private fun run(client: WorkflowClient, options: WorkflowOptions, stalls: String, times: Int = 1): WorkflowOutput {
        activities.stalls = stalls; activities.times = times; activities.seen.clear()
        val exec = WorkflowClient.start(client.newWorkflowStub(SagaWorkflow::class.java, options)::run, WorkflowInput(workflowName = "stall", commandHoldPollMs = HOLD_MS))
        return client.newUntypedWorkflowStub(exec.workflowId).getResult(WorkflowOutput::class.java)
    }

    @Test fun `a command step that ran out of time runs again and knows it`(client: WorkflowClient, options: WorkflowOptions) {
        assertEquals(true, run(client, options, "opcua.write").completed)
        assertEquals(listOf("transform.map" to false, "opcua.write" to false, "opcua.write" to true), activities.seen.toList())
    }

    @Test fun `a command step that runs out of time again holds before it is tried once more`(env: TestWorkflowEnvironment, client: WorkflowClient, options: WorkflowOptions) {
        val before = env.currentTimeMillis()
        assertEquals(true, run(client, options, "opcua.write", times = 2).completed)
        assertEquals(listOf(false, true, true), activities.seen.filter { it.first == "opcua.write" }.map { it.second })
        assertTrue(env.currentTimeMillis() - before >= HOLD_MS)
    }

    @Test fun `another step that ran out of time fails the run`(client: WorkflowClient, options: WorkflowOptions) {
        assertEquals(false, run(client, options, "transform.map").completed)
        assertEquals(0, activities.seen.count { it.first == "opcua.write" })
    }

    private companion object { const val STEP_MS = 1_500L; const val HOLD_MS = 600_000L }
}
