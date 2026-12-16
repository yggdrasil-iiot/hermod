package yggdrasil.hermod.runtime

/** Client boundary to the durable engine (§7.2). v0.1: Temporal-backed via TemporalEnginePort. */
interface EnginePort {
    fun start(workflowId: String, input: WorkflowInput): String
    fun signalApproval(workflowId: String)
    fun signalReject(workflowId: String, reason: String)
    fun signalRetry(workflowId: String, nodeId: String)   // v0.4b: re-attempt a PARKED node (interactive run)
    fun signalAbort(workflowId: String)                   // v0.4b: graceful reverse-topo compensation of the run
    fun queryStatus(workflowId: String): String   // v0.1: execution status name via DescribeWorkflowExecution gRPC
    fun queryNodeStates(workflowId: String): Map<String, String>  // v0.3f: per-node states for the operator canvas
    fun queryCompensationTimeline(workflowId: String): List<CompensationEvent>  // v0.4c: ordered compensation results
    fun awaitResult(workflowId: String): WorkflowOutput

    /**
     * R01 / H2 item 9: the compensation timeline of one execution of [workflowId]. An engine whose retry resumes the
     * same execution (Temporal) has one timeline per workflowId; an engine that re-runs keeps one per execution.
     */
    fun queryCompensationTimeline(workflowId: String, executionInstanceId: String): List<CompensationEvent> =
        queryCompensationTimeline(workflowId)

    /** R01 D4: true when a retry re-runs the whole workflow as a new execution (Conductor); false for a resume. */
    val retryStartsNewExecution: Boolean get() = false

    /**
     * R01 D4/D10: re-runs [workflowId] from the start as the execution [executionInstanceId]. Throws
     * [RetryRefused] when the re-run was not sent. Only for an engine whose [retryStartsNewExecution] is true.
     */
    fun rerun(workflowId: String, executionInstanceId: String): Unit =
        throw UnsupportedOperationException("this engine resumes; it has no full re-run")

    /**
     * R01 D3: the engine id of the run started for [executionInstanceId], or null when none is found. Recovers a
     * start whose answer was lost. [runIdHint] is the id the caller chose, when the engine lets it choose one.
     */
    fun findStarted(runIdHint: String?, workflowName: String, executionInstanceId: String): String? = null
}

/** A full re-run was not sent; [message] says why. The engine received nothing. */
class RetryRefused(message: String) : RuntimeException(message)
