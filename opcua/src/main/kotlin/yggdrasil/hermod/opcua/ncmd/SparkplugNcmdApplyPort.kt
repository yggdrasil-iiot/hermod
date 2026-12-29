package yggdrasil.hermod.opcua.ncmd

import yggdrasil.hermod.sdk.ApplyOutcome
import yggdrasil.hermod.sdk.ApplyPort
import yggdrasil.hermod.sdk.ApplyState
import yggdrasil.hermod.sdk.DoneClearMode
import yggdrasil.hermod.sdk.ReadResult
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * An [ApplyPort] that records each command as an attempt (R02). Blocks that know their execution, step and
 * request call these instead of the plain methods; the plain methods stay for callers without that context
 * (compensation, the CLI).
 */
interface TrackedApplyPort : ApplyPort {
    /** The first stored attempt for [key], or null when none was made (its prior value is reused on a re-run). */
    fun firstAttempt(key: AttemptKey): Attempt?
    fun write(key: AttemptKey, nodeId: String, type: String, value: String, prior: String?): ApplyOutcome
    fun call(key: AttemptKey, commandNodeId: String, doneNodeId: String, timeoutMs: Long, doneClear: DoneClearMode): ApplyOutcome
}

/**
 * "Approach B" [ApplyPort]: instead of writing OPC-UA directly (R1), hermod publishes a
 * Sparkplug B NCMD to Bifrost's Heimdall (the command edge) over MQTT and awaits the correlated
 * answer on Heimdall's RESULT topic.
 *
 * Topics follow Heimdall's wire contract (bifrost `docs/INTEGRATION.md`): commands on
 * `spBv1.0/<group>/NCMD/<edge>`, reads on `bifrost/<group>/QUERY/<edge>`, and every answer
 * (command outcome, read-back, overload refusal) on `bifrost/<group>/RESULT/<edge>`. QUERY and
 * RESULT are not Sparkplug topics; the payloads are still Sparkplug B encoded ([SpbCodec]).
 *
 * Correlation: `cmdId` = the request payload uuid; the bridge echoes it in the response uuid.
 * Fail-closed: every method has a deadline; a missing/late/duplicate/unknown response yields a
 * NOT-confirmed outcome (never throws out of an ApplyPort method).
 *
 * R02 outcomes: a bridge answer gives APPLIED or REFUSED; a publish that fails gives REFUSED (nothing was sent);
 * no answer after a publish gives UNCONFIRMED. The tracked methods ([TrackedApplyPort]) store each attempt in
 * [attempts] before publishing and never send a second attempt while the last one is UNCONFIRMED and unresolved
 * (C3). A response that arrives after its wait ended is stored as a late response (C6).
 *
 * Every worker hears every answer. One that belongs to a command another worker sent settles that worker's attempt, so
 * the answer is kept even when the worker that asked for it has stopped.
 *
 * @param transport MQTT seam (Paho in prod, a fake in tests).
 * @param group/edge Sparkplug identity of Heimdall's command edge (topics derived below).
 * @param deadlineMs base await deadline for write/read (call adds the bridge's own poll budget).
 * @param idgen cmdId generator (overridable for deterministic tests).
 * @param signer signs write and call commands for an edge that requires signed commands; null sends
 *   them unsigned. Reads go to the QUERY topic, which the edge does not authorize, so they stay unsigned.
 */
class SparkplugNcmdApplyPort(
    private val transport: MqttTransport,
    private val group: String,
    private val edge: String,
    private val deadlineMs: Long = DEFAULT_DEADLINE_MS,
    private val idgen: () -> String = { UUID.randomUUID().toString() },
    private val signer: CommandSigner? = null,
    private val attempts: CommandAttemptStore = InMemoryCommandAttemptStore(),
    private val now: () -> Long = System::currentTimeMillis,
) : TrackedApplyPort, AutoCloseable {

    private val ncmdTopic  = "spBv1.0/$group/NCMD/$edge"
    private val queryTopic  = "bifrost/$group/QUERY/$edge"
    private val resultTopic = "bifrost/$group/RESULT/$edge"

    private val pending = ConcurrentHashMap<String, CompletableFuture<NcmdResponse>>()

    init {
        transport.subscribe(resultTopic) { onResponse(it) }
    }

    private fun onResponse(bytes: ByteArray) {
        val resp = try { SpbCodec.decodeResponse(bytes) } catch (_: Exception) { return }
        // remove returns null for a cmdId nobody waits for here: another port's, a late one, a duplicate or an unknown one.
        pending.remove(resp.cmdId)?.complete(resp) ?: notAwaitedHere(resp)
    }

    private fun notAwaitedHere(resp: NcmdResponse) {
        try {
            if (attempts.byCmdId(resp.cmdId) == null) return   // unknown or a read: nothing to keep
            if (attempts.settle(resp.cmdId, stateOf(resp), resp.detail, now())) return   // its own port was still waiting
            // Read after the settle: the answer that settled the attempt, heard once more, has nothing late about it.
            if (attempts.byCmdId(resp.cmdId)?.state == stateOf(resp)) return
            attempts.recordLate(LateResponse(resp.cmdId, resp.ok, resp.detail, now(), attempts.resolution(resp.cmdId) != null))
        } catch (e: Exception) {
            System.err.println("[hermod] response for ${resp.cmdId} not recorded: ${e.message}")
        }
    }

    private fun stateOf(resp: NcmdResponse) = if (resp.ok) AttemptState.APPLIED else AttemptState.REFUSED

    /** What happened to one published command. */
    private sealed interface Exchange {
        data class Answered(val resp: NcmdResponse) : Exchange
        data class NotSent(val reason: String) : Exchange
        data object NoAnswer : Exchange
    }

    /** Registers a future, publishes the command, and awaits its correlated response up to [deadline]. */
    private fun send(cmdId: String, topic: String, cmd: NcmdCommand, deadline: Long): Exchange {
        val future = CompletableFuture<NcmdResponse>()
        pending[cmdId] = future
        try {
            try {
                transport.publish(topic, SpbCodec.encodeCommand(cmd))
            } catch (e: Exception) {
                return Exchange.NotSent(e.message ?: e.javaClass.simpleName)
            }
            return try { Exchange.Answered(future.get(deadline, TimeUnit.MILLISECONDS)) }
            catch (_: TimeoutException) { Exchange.NoAnswer }
            catch (_: Exception) { Exchange.NoAnswer }
        } finally {
            pending.remove(cmdId)
        }
    }

    private fun exchange(cmdId: String, topic: String, cmd: NcmdCommand, deadline: Long): NcmdResponse? =
        (send(cmdId, topic, cmd, deadline) as? Exchange.Answered)?.resp

    /** Untracked outcome: the same three states, without a stored attempt. */
    private fun outcome(op: String, cmdId: String, x: Exchange): ApplyOutcome = when (x) {
        is Exchange.Answered -> ApplyOutcome(x.resp.ok, x.resp.detail, cmdId = cmdId)
        is Exchange.NotSent -> ApplyOutcome(false, "ncmd $op not sent: ${x.reason}", ApplyState.REFUSED, cmdId)
        Exchange.NoAnswer -> ApplyOutcome(false, "ncmd $op timeout", ApplyState.UNCONFIRMED, cmdId)
    }

    /** Adds `sub`/`sig` when a [signer] is configured. */
    private fun signed(cmd: NcmdCommand): NcmdCommand = signer?.let {
        cmd.copy(sub = it.principal, sig = it.sign(group, edge, cmd.cmdId, cmd.name, cmd.value, cmd.type))
    } ?: cmd

    override fun read(nodeId: String): ReadResult {
        val cmdId = idgen()
        val resp = exchange(cmdId, queryTopic, NcmdCommand(cmdId, "read", nodeId, null, ""), deadlineMs)
            ?: return ReadResult(null, false)
        return ReadResult(resp.value, resp.good ?: false)
    }

    private fun writeCommand(cmdId: String, nodeId: String, type: String, value: String): NcmdCommand {
        val v: Any = if (type == "Double") value.toDouble() else value
        return signed(NcmdCommand(cmdId, "write", nodeId, v, type))
    }

    override fun write(nodeId: String, type: String, value: String): ApplyOutcome {
        val cmdId = idgen()
        return outcome("write", cmdId, send(cmdId, ncmdTopic, writeCommand(cmdId, nodeId, type, value), deadlineMs))
    }

    override fun firstAttempt(key: AttemptKey): Attempt? = attempts.first(key)

    override fun write(key: AttemptKey, nodeId: String, type: String, value: String, prior: String?): ApplyOutcome =
        tracked(key, "write", nodeId, value, prior, deadlineMs) { cmdId ->
            send(cmdId, ncmdTopic, writeCommand(cmdId, nodeId, type, value), deadlineMs)
        }

    override fun call(key: AttemptKey, commandNodeId: String, doneNodeId: String, timeoutMs: Long,
                      doneClear: DoneClearMode): ApplyOutcome {
        if (doneClear != DoneClearMode.ON_RELEASE) {
            return ApplyOutcome(ok = false, detail = "doneClear mode $doneClear not implemented in the NCMD apply path")
        }
        return tracked(key, "call", commandNodeId, null, null, deadlineMs + timeoutMs) { cmdId ->
            send(cmdId, ncmdTopic, callCommand(cmdId, commandNodeId, doneNodeId, timeoutMs), deadlineMs + timeoutMs)
        }
    }

    /**
     * The R02 decision for one request: reuse what is stored, hold, or send a new attempt.
     *  - last attempt APPLIED, or UNCONFIRMED resolved as APPLIED: answer APPLIED, send nothing;
     *  - last attempt UNCONFIRMED with no resolution: answer UNCONFIRMED, send nothing (C3, C7);
     *  - last attempt SENDING past its deadline: the process stopped while waiting, so it becomes UNCONFIRMED;
     *  - last attempt SENDING within its deadline: another worker is waiting on it; answer UNCONFIRMED, send nothing;
     *  - no attempt, REFUSED, or UNCONFIRMED resolved as NOT_APPLIED: store a new attempt with a fresh cmdId, then send.
     */
    private fun tracked(key: AttemptKey, op: String, target: String, value: String?, prior: String?, deadline: Long,
                        publish: (String) -> Exchange): ApplyOutcome {
        var last = attempts.latest(key)
        if (last != null && last.state == AttemptState.SENDING) {
            if (now() - last.createdAtMs <= deadline + STALE_MARGIN_MS) {
                return ApplyOutcome(false, "ncmd $op ${last.cmdId} is still waiting for an answer", ApplyState.UNCONFIRMED, last.cmdId)
            }
            attempts.settle(last.cmdId, AttemptState.UNCONFIRMED, "no answer before the process stopped waiting", now())
            last = attempts.byCmdId(last.cmdId)
        }
        when (last?.state) {
            AttemptState.APPLIED -> return ApplyOutcome(true, "already applied (${last.cmdId})", cmdId = last.cmdId)
            AttemptState.UNCONFIRMED -> {
                val r = attempts.resolution(last.cmdId)
                    ?: return ApplyOutcome(false, "ncmd $op ${last.cmdId} is unconfirmed and awaits a resolution", ApplyState.UNCONFIRMED, last.cmdId)
                if (r.outcome == ResolutionOutcome.APPLIED) {
                    return ApplyOutcome(true, "resolved as applied by ${r.resolvedBy} (${last.cmdId})", cmdId = last.cmdId)
                }
            }
            else -> {}
        }
        val first = attempts.first(key)
        val cmdId = idgen()
        val attempt = Attempt(key, (last?.attemptNo ?: 0) + 1, cmdId, op, target, value,
            hasPrior = first?.hasPrior ?: (prior != null), prior = first?.prior ?: prior,
            state = AttemptState.SENDING, detail = "", createdAtMs = now())
        if (!attempts.insert(attempt)) {
            // Another worker stored this attempt first; it owns the send.
            return ApplyOutcome(false, "ncmd $op for ${key.businessRequestId} is being sent by another worker", ApplyState.UNCONFIRMED, null)
        }
        return when (val x = publish(cmdId)) {
            is Exchange.Answered -> {
                attempts.settle(cmdId, stateOf(x.resp), x.resp.detail, now())
                ApplyOutcome(x.resp.ok, x.resp.detail, cmdId = cmdId)
            }
            is Exchange.NotSent -> {
                attempts.settle(cmdId, AttemptState.REFUSED, "not sent: ${x.reason}", now())
                ApplyOutcome(false, "ncmd $op not sent: ${x.reason}", ApplyState.REFUSED, cmdId)
            }
            Exchange.NoAnswer -> {
                attempts.settle(cmdId, AttemptState.UNCONFIRMED, "no answer within ${deadline} ms", now())
                ApplyOutcome(false, "ncmd $op timeout", ApplyState.UNCONFIRMED, cmdId)
            }
        }
    }

    override fun call(commandNodeId: String, doneNodeId: String, timeoutMs: Long,
                      doneClear: DoneClearMode): ApplyOutcome {
        // Fail closed BEFORE publishing if we can't complete this equipment's handshake on the NCMD path.
        // Only ON_RELEASE is supported (symmetric with OpcUaApplyPort direct); Heimdall releases the
        // trigger after confirm so the equipment rearms. explicit-reset / master-clears are declared in the
        // enum but unimplemented on both apply paths → fail closed (no actuation, no NCMD published).
        if (doneClear != DoneClearMode.ON_RELEASE) {
            return ApplyOutcome(ok = false,
                detail = "doneClear mode $doneClear not implemented in the NCMD apply path")
        }
        val cmdId = idgen()
        // The bridge itself may poll up to timeoutMs; add that to our base deadline.
        return outcome("call", cmdId, send(cmdId, ncmdTopic, callCommand(cmdId, commandNodeId, doneNodeId, timeoutMs), deadlineMs + timeoutMs))
    }

    private fun callCommand(cmdId: String, commandNodeId: String, doneNodeId: String, timeoutMs: Long) =
        signed(NcmdCommand(cmdId, "call", commandNodeId, true, "Boolean", doneNode = doneNodeId, timeoutMs = timeoutMs))

    override fun close() {
        try { transport.close() } catch (_: Exception) {}
    }

    companion object {
        /** Base await deadline for write and read; a call waits this plus the bridge's own poll budget. */
        const val DEFAULT_DEADLINE_MS = 15_000L

        /** Slack added to an attempt's deadline before a SENDING row is taken as abandoned by a stopped process. */
        const val STALE_MARGIN_MS = 5_000L

        fun default(): SparkplugNcmdApplyPort {
            val url   = System.getenv("HERMOD_MQTT_URL") ?: "tcp://localhost:1883"
            // Defaults = Heimdall's own (NcmdOpcUaBridgeMain: SPB_GROUP, SPB_EDGE).
            val group = System.getenv("HERMOD_SPB_GROUP") ?: "Bifrost:Line1"
            val edge  = System.getenv("HERMOD_SPB_EDGE") ?: "recipe-edge-cmd"
            // Read before connecting: half a signer configuration fails here, not on the first command.
            val signer = CommandSigner.fromEnv()
            println(if (signer == null) "[hermod] ncmd commands are unsigned"
                    else "[hermod] ncmd commands are signed as ${signer.principal}")
            val transport = PahoMqttTransport(url, "hermod-ncmd-${UUID.randomUUID()}")
            return SparkplugNcmdApplyPort(transport, group, edge, signer = signer, attempts = JdbcCommandAttemptStore())
        }
    }
}
