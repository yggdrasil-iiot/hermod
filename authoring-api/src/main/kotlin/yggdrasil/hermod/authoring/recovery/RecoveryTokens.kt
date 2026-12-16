package yggdrasil.hermod.authoring.recovery

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import java.io.File
import java.security.MessageDigest

/**
 * H3 contract D2 and D3 (docs/contracts/h3-recovery-api.md): the bearer tokens that may read the recovery API and the
 * streams each may read. The file holds one JSON object per line:
 *
 *     {"consumer": "twin-line-1", "sha256": "<hex SHA-256 of the token>", "streams": ["line-1"]}
 *
 * Only the hash is kept; a presented token is hashed and compared with every entry in constant time. Neither tokens
 * nor hashes are logged or returned.
 */
class RecoveryTokens(private val entries: List<Entry>) {

    @JsonIgnoreProperties(ignoreUnknown = false)
    data class Entry(val consumer: String, val sha256: String, val streams: Set<String>) {
        override fun toString() = "Entry(consumer=$consumer, streams=$streams)"   // never the hash
    }

    private val hashes = entries.map { hex(it.sha256) }

    /** The entry whose hash matches [token], or null. Every entry is compared, whatever matches first. */
    fun authenticate(token: String): Entry? {
        val presented = MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
        var found: Entry? = null
        for (i in entries.indices) if (MessageDigest.isEqual(presented, hashes[i]) && found == null) found = entries[i]
        return found
    }

    companion object {
        const val ENV = "HERMOD_RECOVERY_TOKENS"
        private val HEX64 = Regex("^[0-9a-f]{64}$")

        /** Parses a token file. Any problem is an [IllegalArgumentException]: a bad file stops startup. */
        fun parse(text: String): RecoveryTokens {
            val mapper = jacksonObjectMapper()
            val entries = text.lines().map { it.trim() }.filter { it.isNotEmpty() }.mapIndexed { i, line ->
                val e = try { mapper.readValue<Entry>(line) }
                        catch (e: Exception) { throw IllegalArgumentException("$ENV line ${i + 1} unreadable", e) }
                require(e.consumer.isNotBlank()) { "$ENV line ${i + 1}: consumer is blank" }
                require(HEX64.matches(e.sha256)) { "$ENV line ${i + 1}: sha256 is not 64 lowercase hex digits" }
                require(e.streams.isNotEmpty() && e.streams.none { it.isBlank() }) { "$ENV line ${i + 1}: streams is empty" }
                e
            }
            require(entries.isNotEmpty()) { "$ENV has no tokens" }
            require(entries.map { it.sha256 }.toSet().size == entries.size) { "$ENV lists the same token twice" }
            return RecoveryTokens(entries)
        }

        /** The configured tokens, or null when [ENV] is unset: the recovery API is then disabled. */
        fun fromEnv(env: (String) -> String? = System::getenv): RecoveryTokens? {
            val path = env(ENV)?.takeIf { it.isNotBlank() } ?: return null
            val file = File(path)
            require(file.isFile) { "$ENV=$path is not a readable file" }
            return parse(file.readText())
        }

        private fun hex(s: String) = ByteArray(32) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
