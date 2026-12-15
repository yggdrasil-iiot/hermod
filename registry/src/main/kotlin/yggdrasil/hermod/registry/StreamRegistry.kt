package yggdrasil.hermod.registry

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import java.io.File

/**
 * R01 D2: the streams a Hermod deployment serves. v1 allows exactly one stream per deployment; serving two
 * equipment means two deployments. The file is JSON:
 *
 *     {"version": 1, "streams": [{"streamId": "...", "group": "...", "edge": "...", "equipmentRef": "..."}]}
 *
 * The twin keeps a copy of the file and its SHA-256, so it is read as given and never rewritten here.
 */
@JsonIgnoreProperties(ignoreUnknown = false)
data class StreamEntry(val streamId: String, val group: String, val edge: String, val equipmentRef: String)

@JsonIgnoreProperties(ignoreUnknown = false)
data class StreamRegistryFile(val version: Int, val streams: List<StreamEntry>)

object StreamRegistry {
    const val ENV = "HERMOD_STREAM_REGISTRY"

    /** Parses and checks a registry file. Any problem is an [IllegalArgumentException]: a bad file stops startup. */
    fun parse(json: String): StreamEntry {
        val f = try { jacksonObjectMapper().readValue<StreamRegistryFile>(json) }
                catch (e: Exception) { throw IllegalArgumentException("stream registry unreadable: ${e.message}", e) }
        require(f.version == 1) { "stream registry version ${f.version} is not supported (expected 1)" }
        require(f.streams.size == 1) { "stream registry v1 allows exactly one stream per deployment, found ${f.streams.size}" }
        val s = f.streams.single()
        for ((name, v) in listOf("streamId" to s.streamId, "group" to s.group, "edge" to s.edge, "equipmentRef" to s.equipmentRef)) {
            require(v.isNotBlank()) { "stream registry: $name is blank" }
        }
        return s
    }

    /** The configured stream, or null when [ENV] is unset (no stream: instances get no runGeneration). */
    fun fromEnv(env: (String) -> String? = System::getenv): StreamEntry? {
        val path = env(ENV)?.takeIf { it.isNotBlank() } ?: return null
        val file = File(path)
        require(file.isFile) { "$ENV=$path is not a readable file" }
        return parse(file.readText())
    }
}
