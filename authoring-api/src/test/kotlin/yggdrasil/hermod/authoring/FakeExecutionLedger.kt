package yggdrasil.hermod.authoring

import yggdrasil.hermod.registry.ExecutionLedger
import yggdrasil.hermod.registry.ExecutionLedger.Claim
import yggdrasil.hermod.registry.ExecutionLedger.Instance
import yggdrasil.hermod.registry.ExecutionLedger.Origin
import yggdrasil.hermod.registry.ExecutionLedger.Request
import yggdrasil.hermod.registry.ExecutionLedger.State
import java.util.UUID

/** In-memory [ExecutionLedger] with the same decisions as the JDBC one (ExecutionLedgerTest covers that one). */
class FakeExecutionLedger(streamId: String? = "line-1", private val now: () -> Long = System::currentTimeMillis) :
    ExecutionLedger({ error("no database in this test") }, streamId) {
    val instances = LinkedHashMap<String, Instance>()
    val requests = LinkedHashMap<String, Request>()
    private var generation = 0L

    @Synchronized override fun claimStart(key: String, action: String, target: String, runId: String?): Claim {
        repeat(key)?.let { return it }
        activeInStream()?.let { return Claim.Busy(it) }
        val i = issue(runId, Origin.START, null)
        requests[key] = Request(action, target, i.id)
        return Claim.Issued(i)
    }

    @Synchronized override fun claimRerun(key: String, runId: String, previousInstanceId: String?): Claim {
        repeat(key)?.let { return it }
        previousInstanceId?.let { p -> instances[p]?.takeIf { it.state in live }?.let { instances[p] = it.copy(state = State.ENDED) } }
        activeInStream()?.let { return Claim.Busy(it) }
        val i = issue(runId, Origin.RERUN, previousInstanceId)
        requests[key] = Request("RETRY", runId, i.id)
        return Claim.Issued(i)
    }

    @Synchronized override fun claimResume(key: String, runId: String, currentInstanceId: String): Claim {
        repeat(key)?.let { return it }
        requests[key] = Request("RETRY", runId, currentInstanceId)
        return Claim.Linked(currentInstanceId)
    }

    @Synchronized override fun markStarted(id: String, runId: String) {
        instances[id]?.takeIf { it.state == State.PENDING_START }?.let { instances[id] = it.copy(state = State.ACTIVE, runId = runId) }
    }
    @Synchronized override fun refuse(id: String, reason: String) {
        instances[id]?.takeIf { it.state == State.PENDING_START }?.let { instances[id] = it.copy(state = State.REFUSED, refusal = reason) }
    }
    @Synchronized override fun abandon(key: String, id: String) {
        if (requests[key]?.executionInstanceId == id) requests.remove(key)
        if (instances[id]?.state == State.PENDING_START) instances.remove(id)
    }
    @Synchronized override fun releaseResume(key: String) { if (requests[key]?.action == "RETRY") requests.remove(key) }
    @Synchronized override fun end(id: String) {
        instances[id]?.takeIf { it.state in live }?.let { instances[id] = it.copy(state = State.ENDED) }
    }
    @Synchronized override fun endForRun(runId: String) {
        instances.values.filter { it.runId == runId && it.state == State.ACTIVE }.forEach { instances[it.id] = it.copy(state = State.ENDED) }
    }
    @Synchronized override fun get(id: String): Instance? = instances[id]
    @Synchronized override fun request(key: String): Request? = requests[key]
    @Synchronized override fun activeInStream(): Instance? =
        if (streamId == null) null else instances.values.firstOrNull { it.streamId == streamId && it.state in live }

    /** Test hook: make an instance look older (for the PENDING_START recovery window). */
    @Synchronized fun age(id: String, byMs: Long) { instances[id]?.let { instances[id] = it.copy(createdAtEpochMs = it.createdAtEpochMs - byMs) } }

    private fun repeat(key: String): Claim.Repeat? = requests[key]?.let { Claim.Repeat(it, instances[it.executionInstanceId]) }

    private fun issue(runId: String?, origin: Origin, previous: String?): Instance {
        val i = Instance(UUID.randomUUID().toString(), runId, streamId, streamId?.let { ++generation }, origin, previous,
            State.PENDING_START, null, now())
        instances[i.id] = i
        return i
    }

    private val live = setOf(State.PENDING_START, State.ACTIVE)
}
