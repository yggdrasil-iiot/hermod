package yggdrasil.hermod.authoring

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import yggdrasil.hermod.opcua.ncmd.Attempt
import yggdrasil.hermod.opcua.ncmd.AttemptState
import yggdrasil.hermod.opcua.ncmd.CommandAttemptStore
import yggdrasil.hermod.opcua.ncmd.JdbcCommandAttemptStore
import yggdrasil.hermod.opcua.ncmd.Resolution
import yggdrasil.hermod.opcua.ncmd.ResolutionOutcome

@Configuration
class CommandAttemptConfig {
    @Bean fun commandAttemptStore(): CommandAttemptStore = JdbcCommandAttemptStore()
}

/**
 * Operator view of NCMD command attempts (R02, `docs/contracts/r02-command-tracking.md`).
 *
 * A held step (C3) goes on only after a resolution is recorded here (C7). The operator gathers the evidence in the
 * contract's order (C4): the device state read back, a late response (listed below), then the Bifrost command
 * ledger. Hermod does not read the Bifrost ledger itself.
 */
@RestController
@RequestMapping("/api/commands")
class CommandAttemptController(private val store: CommandAttemptStore) {
    internal var now: () -> Long = System::currentTimeMillis

    data class ResolveRequest(
        val resolvedBy: String? = null,
        val outcome: String? = null,
        val evidence: String? = null,
        val note: String? = null,
    )

    /** UNCONFIRMED attempts that have no resolution yet, oldest first. */
    @GetMapping("/unconfirmed")
    fun unconfirmed(): List<Map<String, Any?>> = store.openUnconfirmed().map(::view)

    /** One attempt with its late responses and its resolution. */
    @GetMapping("/{cmdId}")
    fun get(@PathVariable cmdId: String): ResponseEntity<Any> {
        val a = store.byCmdId(cmdId) ?: return ResponseEntity.status(404).body(mapOf("error" to "unknown-command"))
        return ResponseEntity.ok(view(a) + mapOf(
            "lateResponses" to store.lateResponses(cmdId),
            "resolution" to store.resolution(cmdId),
        ))
    }

    /**
     * Records C7's resolution. 400 when a field is missing or the outcome is not APPLIED / NOT_APPLIED; 404 for an
     * unknown cmdId; 409 when the attempt is not UNCONFIRMED or already has a resolution.
     */
    @PostMapping("/{cmdId}/resolution")
    fun resolve(@PathVariable cmdId: String, @RequestBody req: ResolveRequest): ResponseEntity<Any> {
        val by = req.resolvedBy?.takeIf { it.isNotBlank() }
        val evidence = req.evidence?.takeIf { it.isNotBlank() }
        val outcome = req.outcome?.let { o -> ResolutionOutcome.entries.firstOrNull { it.name == o } }
        if (by == null || evidence == null || outcome == null) {
            return ResponseEntity.badRequest().body(mapOf("error" to "resolution-invalid",
                "detail" to "resolvedBy, evidence and outcome (APPLIED or NOT_APPLIED) are required"))
        }
        val a = store.byCmdId(cmdId) ?: return ResponseEntity.status(404).body(mapOf("error" to "unknown-command"))
        if (a.state != AttemptState.UNCONFIRMED) {
            return ResponseEntity.status(409).body(mapOf("error" to "not-unconfirmed", "state" to a.state.name))
        }
        val r = Resolution(cmdId, by, now(), outcome, evidence, req.note ?: "")
        if (!store.resolve(r)) return ResponseEntity.status(409).body(mapOf("error" to "already-resolved"))
        return ResponseEntity.ok(view(a) + mapOf("resolution" to r))
    }

    private fun view(a: Attempt): Map<String, Any?> = mapOf(
        "cmdId" to a.cmdId,
        "executionInstanceId" to a.key.executionInstanceId,
        "stepId" to a.key.stepId,
        "businessRequestId" to a.key.businessRequestId,
        "attemptNo" to a.attemptNo,
        "op" to a.op,
        "target" to a.target,
        "value" to a.value,
        "state" to a.state.name,
        "detail" to a.detail,
        "createdAt" to a.createdAtMs,
        "answeredAt" to a.answeredAtMs,
    )
}
