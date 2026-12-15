package yggdrasil.hermod.authoring

import yggdrasil.hermod.opcua.ReconciliationProvenance

/** Verifies the ①-published canonical against its manifest by INDEPENDENTLY computing the content hash, checks
 *  Bifrost's publisher attestation when it is present (see [PublisherAttestation]), and records the provenance.
 *  An attestation that is present and fails refuses; with [CanonicalConfig.requireAttestation] a publication
 *  without one refuses too. No git. */
open class ProvenanceService(private val canonical: CanonicalConfig) {
    sealed class Result {
        /** [publisher] is the principal whose attestation verified, null for an unsigned publication. */
        data class Ok(val defRef: String, val contentSha256: String, val publisher: String? = null) : Result()
        object Tampered : Result()        // bootDigest != manifest.contentSha256
        object Unresolvable : Result()    // missing bytes or missing manifest
        data class AttestationRefused(val reason: String) : Result()   // bad attestation, or unsigned when required
    }
    open fun resolve(): Result {
        val digest = canonical.bootDigest ?: return Result.Unresolvable
        val m = canonical.manifest ?: return Result.Unresolvable
        if (m.contentSha256.isBlank() || m.defRef.isBlank()) return Result.Unresolvable
        if (digest != m.contentSha256) return Result.Tampered
        val envelope = canonical.envelopeBytes
        if (envelope == null) {
            return if (canonical.requireAttestation) Result.AttestationRefused("unsigned publication (no ${PublisherAttestation.FILE})")
            else Result.Ok(m.defRef, digest)
        }
        val dir = canonical.versionDir ?: return Result.Unresolvable
        val registry = canonical.registryDir ?: return Result.Unresolvable
        val bytes = canonical.rawBytes ?: return Result.Unresolvable
        val manifestBytes = canonical.manifestBytes ?: return Result.Unresolvable
        return try {
            val publisher = PublisherAttestation.verify(registry, dir.parentFile.name, dir.name, bytes, manifestBytes, m, envelope)
            Result.Ok(m.defRef, digest, publisher)
        } catch (e: PublisherAttestation.Refused) {
            Result.AttestationRefused(e.message ?: "attestation refused")
        }
    }
    open fun record(runId: String, defRef: String, contentSha256: String) =
        ReconciliationProvenance.record(runId, defRef, contentSha256)
}
