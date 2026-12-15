package yggdrasil.hermod.opcua

import yggdrasil.hermod.opcua.ncmd.AttemptKey
import yggdrasil.hermod.sdk.BlockInput

/** How an apply block names one command request for R02 attempt tracking. */
object ApplyAttempts {
    /**
     * `(executionInstanceId, stepId, businessRequestId)`. A run that carries no execution instance (the CLI, a run
     * started before R01) is keyed by its run id instead; a block with no workflow step is keyed by its block id.
     * The business request is the logical node a row writes, or `activate` for the activation call.
     */
    fun key(input: BlockInput, blockId: String, businessRequestId: String) = AttemptKey(
        executionInstanceId = input.executionInstanceId?.takeIf { it.isNotBlank() } ?: "run:${input.runId}",
        stepId = input.stepId?.takeIf { it.isNotBlank() } ?: blockId,
        businessRequestId = businessRequestId,
    )
}
