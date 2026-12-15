package yggdrasil.hermod.sdk

/** Result of reading one OPC-UA node: its value (string-encoded) + whether the StatusCode was Good. */
data class ReadResult(val value: String?, val good: Boolean)

/**
 * How a command attempt ended (R02 C2, `docs/contracts/r02-command-tracking.md`).
 *  - [APPLIED]: the device or bridge confirmed it.
 *  - [REFUSED]: it was refused, or it failed before it was sent.
 *  - [UNCONFIRMED]: it was sent and no answer came before the deadline, or the process restarted while
 *    waiting. The step holds: no resend, no compensation, not done, until an operator records a resolution.
 */
enum class ApplyState { APPLIED, REFUSED, UNCONFIRMED }

/**
 * Outcome of a write or call (incl. its confirm-by-read). `ok=false` means NOT confirmed.
 *
 * [state] and [cmdId] were added by R02 C8 with defaults, so existing callers and plugins compile unchanged:
 * `ok=true` maps to [ApplyState.APPLIED] and `ok=false` to [ApplyState.REFUSED]. Only the Sparkplug NCMD path
 * produces [ApplyState.UNCONFIRMED].
 */
data class ApplyOutcome(
    val ok: Boolean,
    val detail: String,
    val state: ApplyState = if (ok) ApplyState.APPLIED else ApplyState.REFUSED,
    val cmdId: String? = null,
) {
    init {
        require(ok == (state == ApplyState.APPLIED)) { "ok=$ok contradicts state=$state" }
    }
}

/**
 * Thrown by an apply block when a command attempt is [ApplyState.UNCONFIRMED] (R02 C3). Each engine holds the
 * step on it instead of failing: the step neither completes, retries a send, nor compensates until a resolution
 * exists. Re-running the step afterwards finds the stored attempt and its resolution and sends nothing again.
 */
class CommandUnconfirmed(val cmdId: String, message: String) : RuntimeException(message)

/**
 * How the equipment clears the activate done-bit so the next command sees a fresh rising edge.
 * Only [ON_RELEASE] is implemented in the R1 direct apply path; the others are declared so a model
 * can carry equipment intent, and fail closed if used (see the design spec 2026-07-02).
 */
enum class DoneClearMode {
    ON_RELEASE,       // equipment clears done when the master de-asserts the trigger (standard rung handshake)
    EXPLICIT_RESET,   // equipment latches done until a separate reset/ack node is written
    MASTER_CLEARS;    // the master writes done=false directly (where done is client-writable)

    companion object {
        /** Map the Git-model kebab token to a mode; null for absent OR unknown (kept exact = fail-closed). */
        fun fromToken(token: String?): DoneClearMode? = when (token) {
            "on-release" -> ON_RELEASE
            "explicit-reset" -> EXPLICIT_RESET
            "master-clears" -> MASTER_CLEARS
            else -> null
        }
    }
}

/**
 * The physical-apply boundary (R1 = direct OPC-UA via Milo; R2 swaps in a bridge delegate).
 * Blocks depend ONLY on this interface; the worker injects an OpcUaApplyPort, tests a fake.
 */
interface ApplyPort {
    /** Read one node's current value (used for prior-value capture + read-back confirm). */
    fun read(nodeId: String): ReadResult
    /** Write `value` (string, converted per `type`) to `nodeId`, then confirm by read-back equality. */
    fun write(nodeId: String, type: String, value: String): ApplyOutcome
    /**
     * Invoke a command/method node, confirm by a rising edge (false->true) on `doneNodeId` within `timeoutMs`,
     * then complete the handshake per `doneClear` so the next call sees a fresh edge.
     */
    fun call(commandNodeId: String, doneNodeId: String, timeoutMs: Long,
             doneClear: DoneClearMode = DoneClearMode.ON_RELEASE): ApplyOutcome
}
