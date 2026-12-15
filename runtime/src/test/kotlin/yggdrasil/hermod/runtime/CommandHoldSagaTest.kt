package yggdrasil.hermod.runtime

import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowOptions
import io.temporal.testing.TestWorkflowExtension
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.RegisterExtension
import org.testcontainers.containers.PostgreSQLContainer
import yggdrasil.hermod.core.WorkflowDef
import yggdrasil.hermod.core.WorkflowStep
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * R02 C3 on Temporal: a step whose command is unconfirmed holds. The run neither fails nor compensates while it
 * holds, and it goes on when the step runs again and finds a resolution. Same harness as InterventionSagaTest.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CommandHoldSagaTest {
    private val pg = PostgreSQLContainer("postgres:16")
    private val probe = InterventionProbeActivities(BlockActivitiesImpl())

    @JvmField @RegisterExtension
    val testEnv: TestWorkflowExtension = TestWorkflowExtension.newBuilder()
        .setWorkflowTypes(SagaWorkflowImpl::class.java)
        .setActivityImplementations(probe)
        .setWorkflowClientOptions(DataConverterSupport.clientOptions())
        .build()

    @BeforeAll fun up() {
        pg.start()
        DbTestSupport.override(pg.jdbcUrl, pg.username, pg.password)
        DbTestSupport.exec("CREATE TABLE source_rows (id TEXT PRIMARY KEY, val TEXT NOT NULL)")
        DbTestSupport.exec("CREATE TABLE target_rows (id TEXT PRIMARY KEY, val TEXT NOT NULL)")
        BoundWorkflow.bind("hold", RuntimeAssembly.planFor(WorkflowDef("hold", listOf(
            WorkflowStep("db.read", "1.0.0", id = "src"),
            WorkflowStep("db.upsert", "1.2.0", id = "mid", params = mapOf("table" to "target_rows"), wiring = mapOf("rows" to "src.rows")),
            WorkflowStep("transform.map", "1.0.0", id = "sink", wiring = mapOf("rows" to "mid.written")),
        ))))
    }
    @AfterAll fun down() { pg.stop() }

    @BeforeEach fun seed() {
        DbTestSupport.exec("TRUNCATE source_rows"); DbTestSupport.exec("TRUNCATE target_rows")
        DbTestSupport.exec("INSERT INTO source_rows VALUES ('r1','x')")
        probe.holdBlockId = null; probe.holdRemaining.set(0); probe.forwardInputs.clear()
    }

    @Test fun `a held step does not fail or compensate the run, and goes on once it is resolved`(client: WorkflowClient, options: WorkflowOptions) {
        probe.holdBlockId = "transform.map"; probe.holdRemaining.set(3)   // unresolved for three runs of the step
        val stub = client.newWorkflowStub(SagaWorkflow::class.java, options)
        val exec = WorkflowClient.start(stub::run, WorkflowInput(workflowName = "hold", executionInstanceId = "ei-1", commandHoldPollMs = 1_000))
        val out = client.newUntypedWorkflowStub(exec.workflowId).getResult(WorkflowOutput::class.java)
        assertTrue(out.completed, "a held step must not fail the run")
        assertEquals(emptyList(), out.compensatedInReverseOrder, "nothing compensates while a command is unconfirmed")
        assertEquals(4, probe.forwardInputs.count { it.first == "transform.map" })   // 3 holds + the resolved run
        assertEquals("DONE", stub.queryNodeStates()["sink"])
    }

    @Test fun `the step input names its execution instance and step`(client: WorkflowClient, options: WorkflowOptions) {
        val stub = client.newWorkflowStub(SagaWorkflow::class.java, options)
        val exec = WorkflowClient.start(stub::run, WorkflowInput(workflowName = "hold", executionInstanceId = "ei-2"))
        client.newUntypedWorkflowStub(exec.workflowId).getResult(WorkflowOutput::class.java)
        val mid = probe.forwardInputs.single { it.first == "db.upsert" }.second
        assertEquals("ei-2", mid.executionInstanceId); assertEquals("mid", mid.stepId)
    }
}
