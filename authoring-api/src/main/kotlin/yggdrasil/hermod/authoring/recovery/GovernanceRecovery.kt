package yggdrasil.hermod.authoring.recovery

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import yggdrasil.hermod.registry.GovernanceEventLedger
import yggdrasil.hermod.registry.StreamEntry

/**
 * H3 (docs/contracts/h3-recovery-api.md): reads committed governance events of one stream for a consumer that missed
 * MQTT. Reads only: nothing here starts a workflow, calls a device or sends MQTT. Plain class, so the status rules
 * are tested without a web context; [GovernanceEventController] only maps a [Reply] to HTTP.
 *
 * Order of checks: disabled (404), token (401), parameters (400), stream allowed for the token (403), stream registered
 * here (404). A refused request never names another stream or carries its events.
 */
class GovernanceRecovery(
    private val tokens: RecoveryTokens?,           // null: HERMOD_RECOVERY_TOKENS unset, the API is disabled
    private val stream: StreamEntry?,              // the deployment's registered stream (R01 D2), null when none
    private val ledger: GovernanceEventLedger,
) {
    data class Reply(val status: Int, val body: Any, val headers: Map<String, String> = emptyMap())

    private val json = jacksonObjectMapper()

    fun events(authorization: String?, streamId: String?, after: String?, limit: String?): Reply {
        val reader = when (val g = gate(authorization)) { is Reply -> return g; else -> g as RecoveryTokens.Entry }
        val from = after?.let { it.toLongOrNull() ?: return bad("after is not an integer") } ?: 0L
        if (from < 0) return bad("after is below 0")
        val size = limit?.let { it.toIntOrNull() ?: return bad("limit is not an integer") } ?: DEFAULT_LIMIT
        if (size !in 1..MAX_LIMIT) return bad("limit is outside 1..$MAX_LIMIT")
        streamCheck(reader, streamId)?.let { return it }
        val page = ledger.after(streamId!!, from, size + 1)
        val items = page.take(size)
        return Reply(200, linkedMapOf(
            "stream" to streamId,
            "events" to items.map { json.readTree(it.eventJson) },
            "nextPosition" to (items.lastOrNull()?.position ?: from),
            "hasMore" to (page.size > size),
        ))
    }

    /**
     * The latest terminal event of every logical key of the stream, and the position the snapshot was read at. Built
     * from one repeatable-read snapshot of the ledger, so an event committed meanwhile is either in it or after it.
     *
     * "Latest" is the consumer rule of R01: per key the larger run generation wins, whatever the positions, and only
     * between equal generations does the later position win. An event with a generation is never replaced by one
     * without. So a late terminal event of an older execution does not hide the newer execution's outcome.
     */
    fun snapshot(authorization: String?, streamId: String?): Reply {
        val reader = when (val g = gate(authorization)) { is Reply -> return g; else -> g as RecoveryTokens.Entry }
        streamCheck(reader, streamId)?.let { return it }
        val snap = ledger.terminalSnapshot(streamId!!)
        val latest = sortedMapOf<String, Pair<Long?, Map<String, Any?>>>()
        for (e in snap.terminals) {                                     // position order: a later event wins ties
            val event = json.readTree(e.eventJson)
            val generation = e.runGeneration ?: event.path("runGeneration").takeIf { it.isIntegralNumber }?.asLong()
            for (node in event.path("nodes")) {
                val key = node.path("logicalKey").asText("").ifEmpty { null } ?: continue
                val held = latest[key]?.first
                if (held != null && (generation == null || generation < held)) continue
                latest[key] = generation to linkedMapOf("logicalKey" to key, "node" to node, "event" to event)
            }
        }
        return Reply(200, linkedMapOf("stream" to streamId, "position" to snap.position, "keys" to latest.values.map { it.second }))
    }

    /** The token's entry, or the refusal: 404 when disabled, 401 without a valid bearer token. */
    private fun gate(authorization: String?): Any {
        val t = tokens ?: return Reply(404, error("disabled", "the recovery API is not enabled on this deployment"))
        val token = authorization?.takeIf { it.startsWith(BEARER) }?.substring(BEARER.length)?.trim()?.ifEmpty { null }
        return token?.let { t.authenticate(it) }
            ?: Reply(401, error("unauthorized", "a valid bearer token is required"), mapOf("WWW-Authenticate" to "Bearer"))
    }

    private fun streamCheck(reader: RecoveryTokens.Entry, streamId: String?): Reply? {
        if (streamId.isNullOrBlank()) return bad("stream is required")
        if (streamId !in reader.streams) return Reply(403, error("forbidden", "this token may not read the requested stream"))
        if (stream?.streamId != streamId) return Reply(404, error("unknown-stream", "the requested stream is not served here"))
        return null
    }

    private fun bad(message: String) = Reply(400, error("bad-request", message))
    private fun error(code: String, message: String) = linkedMapOf("error" to code, "message" to message)

    companion object {
        const val DEFAULT_LIMIT = 100
        const val MAX_LIMIT = 500
        private const val BEARER = "Bearer "
    }
}
