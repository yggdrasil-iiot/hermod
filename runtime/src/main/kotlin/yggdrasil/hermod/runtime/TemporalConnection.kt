package yggdrasil.hermod.runtime

import io.temporal.serviceclient.WorkflowServiceStubs
import io.temporal.serviceclient.WorkflowServiceStubsOptions

/**
 * Where Temporal's frontend is. The worker, the starter and the control plane all connect through here, so one setting
 * moves all three. Without [ADDRESS_ENV] it is the SDK's own local default, `127.0.0.1:7233`.
 */
object TemporalConnection {
    const val ADDRESS_ENV = "HERMOD_TEMPORAL_ADDRESS"

    fun options(address: String? = System.getenv(ADDRESS_ENV)): WorkflowServiceStubsOptions {
        val options = WorkflowServiceStubsOptions.newBuilder()
        val target = address?.trim().orEmpty()
        if (target.isEmpty()) return options.validateAndBuildWithDefaults()
        val port = target.substringAfterLast(':', "").toIntOrNull()
        require(target.substringBeforeLast(':').isNotEmpty() && port in 1..65535) { "$ADDRESS_ENV must be <host>:<port>, not '$target'" }
        return options.setTarget(target).validateAndBuildWithDefaults()
    }

    fun stubs(): WorkflowServiceStubs = WorkflowServiceStubs.newServiceStubs(options())
}
