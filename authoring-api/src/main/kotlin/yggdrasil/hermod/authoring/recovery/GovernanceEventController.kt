package yggdrasil.hermod.authoring.recovery

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpHeaders
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import yggdrasil.hermod.registry.GovernanceEventLedger
import yggdrasil.hermod.registry.StreamRegistry

/** H3 recovery API (docs/contracts/h3-recovery-api.md). The rules live in [GovernanceRecovery]; this maps them to HTTP. */
@RestController
class GovernanceEventController(private val recovery: GovernanceRecovery) {

    @GetMapping("/api/governance/events")
    fun events(
        @RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
        @RequestParam(required = false) stream: String?,
        @RequestParam(required = false) after: String?,
        @RequestParam(required = false) limit: String?,
    ): ResponseEntity<Any> = recovery.events(authorization, stream, after, limit).toEntity()

    @GetMapping("/api/governance/snapshot")
    fun snapshot(
        @RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
        @RequestParam(required = false) stream: String?,
    ): ResponseEntity<Any> = recovery.snapshot(authorization, stream).toEntity()

    private fun GovernanceRecovery.Reply.toEntity(): ResponseEntity<Any> {
        val b = ResponseEntity.status(status)
        headers.forEach { (k, v) -> b.header(k, v) }
        return b.body(body)
    }
}

@Configuration
class RecoveryConfig {
    /** Reads HERMOD_RECOVERY_TOKENS and HERMOD_STREAM_REGISTRY at startup; a bad file stops startup. */
    @Bean fun governanceRecovery(ledger: GovernanceEventLedger): GovernanceRecovery =
        GovernanceRecovery(RecoveryTokens.fromEnv(), StreamRegistry.fromEnv(), ledger)
}
