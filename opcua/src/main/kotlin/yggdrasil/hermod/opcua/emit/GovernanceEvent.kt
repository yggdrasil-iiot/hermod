package yggdrasil.hermod.opcua.emit

/** One governed setpoint as it appears in an emitted event. */
data class GovernedNode(
    val logicalKey: String,   // e.g. "recipe.rpmSetpoint" -> metric "Setpoint/recipe.rpmSetpoint"
    val value: Double?,       // confirmed/restored value, or desired canonical for STAGED
    val outcome: String,      // real AuditOutcome name, or synthetic "STAGED"
    val opcuaNode: String?,   // resolved NodeId
)

/** Header + governed nodes for one NDATA. Consumed by SpbNodeCodec. */
data class GovernanceEvent(
    val type: String,         // RECONCILING | CONFIRMED | RECON_FAILED
    val runId: String,
    val workflow: String,     // "name:version"
    val engine: String,
    val status: String,       // RAW terminal status, or the parked marker for RECONCILING
    val compOutcome: String,  // NONE | COMPENSATED | COMP_FAILED
    val atMillis: Long,
    val nodes: List<GovernedNode>,
    val defRef: String? = null,   // ③ version reference: git SHA of the canonical that governed this run
    // R01 (docs/contracts/r01-execution-instance.md). Null on events built before R01 (schemaVersion 1).
    val schemaVersion: Int? = null,          // 2 for events stored in the governance_event ledger
    val stream: String? = null,              // stream id; null when no stream is configured
    val eventId: String? = null,             // UUID issued at first store, reused for every resend
    val executionInstanceId: String? = null,
    val runGeneration: Long? = null,         // per-stream; null when no stream is configured
    val eventSequence: Int? = null,          // 1 RECONCILING, 2 terminal
    val position: Long? = null,              // gapless commit order within the stream
)
