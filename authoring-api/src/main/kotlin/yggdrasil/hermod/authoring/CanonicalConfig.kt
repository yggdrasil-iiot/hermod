package yggdrasil.hermod.authoring

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.io.File
import java.security.MessageDigest

/**
 * Points at the ①-published canonical (HERMOD_RECIPE_SETPOINTS → …/registry/recipe/<ref>/<ver>/recipe-setpoints.yaml).
 * Reads the canonical as RAW BYTES once (bootDigest = sha256(bytes)), parses the bean from the same bytes, and reads
 * the sibling manifest.json and, when present, Bifrost's publisher attestation manifest.dsse.json, each once: the
 * bytes checked are the bytes used. No git. When unset, everything is null → the controller fail-closes 409.
 * [requireAttestation] (HERMOD_REQUIRE_ATTESTATION=true) refuses a publication without an attestation.
 */
class CanonicalConfig(val file: File?, val requireAttestation: Boolean = false) {
    val rawBytes: ByteArray? = file?.takeIf { it.isFile }?.readBytes()
    val bootDigest: String? = rawBytes?.let { sha256hex(it) }
    val manifestBytes: ByteArray? = file?.parentFile?.resolve("manifest.json")?.takeIf { it.isFile }?.readBytes()
    val manifest: RecipeManifest? =
        manifestBytes?.let { runCatching { mapper.readValue(it, RecipeManifest::class.java) }.getOrNull() }
    val envelopeBytes: ByteArray? =
        file?.parentFile?.resolve(PublisherAttestation.FILE)?.takeIf { it.isFile }?.readBytes()
    /** recipe/<ref>/<version>/recipe-setpoints.yaml → the registry root, the ref and the version. */
    val versionDir: File? = file?.absoluteFile?.parentFile
    val registryDir: File? = versionDir?.parentFile?.parentFile?.parentFile

    fun yamlText(): String = rawBytes?.toString(Charsets.UTF_8)
        ?: error("no canonical bytes — HERMOD_RECIPE_SETPOINTS must point at a published registry canonical")

    companion object {
        private val mapper = jacksonObjectMapper()
        fun fromEnv(): CanonicalConfig = CanonicalConfig(System.getenv("HERMOD_RECIPE_SETPOINTS")?.let(::File),
            System.getenv("HERMOD_REQUIRE_ATTESTATION")?.trim()?.lowercase() in setOf("true", "on", "1"))
        fun sha256hex(b: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    }
}
