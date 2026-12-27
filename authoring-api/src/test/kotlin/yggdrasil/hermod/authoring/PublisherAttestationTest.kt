package yggdrasil.hermod.authoring

import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.io.File
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * hermod checks Bifrost's publisher attestation (manifest.dsse.json) before a reconciliation run when it is
 * present, and with requireAttestation refuses a publication without one. Envelopes are built here from the format
 * Bifrost documents (docs/RECIPE-PUBLICATION.md), with keys generated per test.
 */
class PublisherAttestationTest {
    private val json = jacksonObjectMapper()
    private val ref = "mix-recipe"
    private val version = "1.0.0"
    private val commit = "0123456789abcdef0123456789abcdef01234567"
    private val canonical = "setpoints:\n  - key: recipe.rpmSetpoint\n    desired: 1500.0\n".toByteArray()
    private val publisher: KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val registry: File = Files.createTempDirectory("hermod-att").toFile()
    private val dir = registry.resolve("recipe/$ref/$version").apply { mkdirs() }

    private fun manifest(sha: String, kind: String = "recipe-setpoints") =
        """{"kind":"$kind","ref":"$ref","version":"$version","defRef":"$commit","contentSha256":"$sha","sourcePath":"s.yaml","publishedAt":1}"""
            .toByteArray()

    private fun register(principal: String, kp: KeyPair) {
        registry.resolve("identity").mkdirs()
        registry.resolve("identity/authorized-keys.jsonl").appendText(
            """{"principal":"$principal","publicKey":"${Base64.getEncoder().encodeToString(kp.public.encoded)}"}""" + "\n")
    }

    private fun policy(rules: String, default: String = "deny") {
        registry.resolve("identity").mkdirs()
        registry.resolve("identity/activation-policy.json").writeText("""{"version":"1","default":"$default","rules":[$rules]}""")
    }

    private val publishRule =
        """{"id":"pub","principal":"publisher","action":"publish","target":"recipe-publication","kind":"recipe-setpoints","ref":"$ref"}"""

    private fun statement(canon: ByteArray, man: ByteArray, who: String = "publisher", r: String = ref,
                          gitCommit: String = commit, kind: String = "recipe-setpoints"): ObjectNode =
        json.createObjectNode().apply {
            put("_type", "https://in-toto.io/Statement/v1")
            putArray("subject").apply {
                addObject().put("name", "recipe-setpoints.yaml").putObject("digest").put("sha256", CanonicalConfig.sha256hex(canon))
                addObject().put("name", "manifest.json").putObject("digest").put("sha256", CanonicalConfig.sha256hex(man))
            }
            put("predicateType", "https://slsa.dev/provenance/v1")
            val build = putObject("predicate").putObject("buildDefinition")
            build.putObject("externalParameters").put("kind", kind).put("ref", r).put("version", version)
                .put("sourcePath", "s.yaml").put("publishedBy", who)
            build.putArray("resolvedDependencies").addObject().put("name", "s.yaml").putObject("digest").put("gitCommit", gitCommit)
        }

    /** DSSE PAE written out independently of the production helper. */
    private fun envelope(st: ObjectNode, signer: KeyPair, type: String = "application/vnd.in-toto+json"): ByteArray {
        val body = json.writeValueAsBytes(st)
        val pae = "DSSEv1 ${type.length} $type ${body.size} ".toByteArray() + body
        val sig = Signature.getInstance("Ed25519").run { initSign(signer.private); update(pae); sign() }
        return json.writeValueAsBytes(json.createObjectNode().apply {
            put("payload", Base64.getEncoder().encodeToString(body)); put("payloadType", type)
            putArray("signatures").addObject().put("keyid", "publisher").put("sig", Base64.getEncoder().encodeToString(sig))
        })
    }

    private fun publishSigned() {
        val m = manifest(CanonicalConfig.sha256hex(canonical))
        dir.resolve("recipe-setpoints.yaml").writeBytes(canonical)
        dir.resolve("manifest.json").writeBytes(m)
        dir.resolve("manifest.dsse.json").writeBytes(envelope(statement(canonical, m), publisher))
        register("publisher", publisher)
        policy(publishRule)
    }

    private fun resolve(require: Boolean = false) =
        ProvenanceService(CanonicalConfig(dir.resolve("recipe-setpoints.yaml"), require)).resolve()

    private fun refusal(require: Boolean = false): String =
        assertIs<ProvenanceService.Result.AttestationRefused>(resolve(require)).reason

    private fun rewriteEnvelope(st: ObjectNode, signer: KeyPair = publisher, type: String = "application/vnd.in-toto+json") =
        dir.resolve("manifest.dsse.json").writeBytes(envelope(st, signer, type))

    private fun manifestBytes() = dir.resolve("manifest.json").readBytes()

    @Test fun `PAE matches the DSSE definition`() {
        assertEquals("DSSEv1 3 t/x 5 hello", String(PublisherAttestation.pae("t/x", "hello".toByteArray())))
    }

    @Test fun `a signed publication verifies and names the publisher`() {
        publishSigned()
        val ok = assertIs<ProvenanceService.Result.Ok>(resolve(require = true))
        assertEquals("publisher", ok.publisher)
        assertEquals(commit, ok.defRef)
    }

    @Test fun `an unsigned publication passes on the hash only when not required`() {
        dir.resolve("recipe-setpoints.yaml").writeBytes(canonical)
        dir.resolve("manifest.json").writeBytes(manifest(CanonicalConfig.sha256hex(canonical)))
        assertNull(assertIs<ProvenanceService.Result.Ok>(resolve()).publisher)
        assertTrue(refusal(require = true).contains("unsigned publication"))
    }

    @Test fun `a present envelope is checked even when not required`() {
        publishSigned()
        registry.resolve("identity/authorized-keys.jsonl").delete()
        register("publisher", KeyPairGenerator.getInstance("Ed25519").generateKeyPair())
        assertTrue(refusal().contains("no signature verifies"))
    }

    @Test fun `an unregistered publisher is refused`() {
        publishSigned()
        registry.resolve("identity/authorized-keys.jsonl").delete()
        assertTrue(refusal().contains("no registered key"))
    }

    @Test fun `a consistent pair replaced under the signature is refused`() {
        publishSigned()
        val other = "setpoints:\n  - key: recipe.rpmSetpoint\n    desired: 9000.0\n".toByteArray()
        dir.resolve("recipe-setpoints.yaml").writeBytes(other)
        dir.resolve("manifest.json").writeBytes(manifest(CanonicalConfig.sha256hex(other)))
        assertTrue(refusal().contains("signed subject"))
    }

    @Test fun `a tampered canonical is still Tampered before the attestation is read`() {
        publishSigned()
        dir.resolve("recipe-setpoints.yaml").appendBytes("x".toByteArray())
        assertIs<ProvenanceService.Result.Tampered>(resolve())
    }

    @Test fun `an envelope for another ref, kind or commit is refused`() {
        publishSigned()
        rewriteEnvelope(statement(canonical, manifestBytes(), r = "other-recipe"))
        assertTrue(refusal().contains("expected recipe-setpoints $ref@$version"))
        rewriteEnvelope(statement(canonical, manifestBytes(), kind = "udt"))
        assertTrue(refusal().contains("statement names udt"))
        rewriteEnvelope(statement(canonical, manifestBytes(), gitCommit = "f".repeat(40)))
        assertTrue(refusal().contains("git commit"))
    }

    @Test fun `a wrong payloadType is refused`() {
        publishSigned()
        rewriteEnvelope(statement(canonical, manifestBytes()), type = "application/json")
        assertTrue(refusal().contains("payloadType"))
    }

    /** One registry holds the grants of every role, so the rules of the others must not stop this reader. */
    @Test fun `grants of the other roles do not refuse the policy`() {
        publishSigned()
        val others = listOf("activate", "approve", "break_glass_approve", "propose_command", "approve_command", "attest_work_order")
            .joinToString("") { """{"id":"$it","principal":"holder-of-$it","action":"$it"},""" }
        policy(others + publishRule)
        assertIs<ProvenanceService.Result.Ok>(resolve(require = true))
        policy(others.replace("attest_work_order", "attest_anything") + publishRule)
        assertTrue(refusal().contains("known action"))
    }

    @Test fun `a signature by another registered principal does not count`() {
        publishSigned()
        val mallory = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        register("mallory", mallory)
        rewriteEnvelope(statement(canonical, manifestBytes()), signer = mallory)
        assertTrue(refusal().contains("no signature verifies"))
    }

    @Test fun `a publisher without the publish grant is refused`() {
        publishSigned()
        policy(publishRule.replace("\"principal\":\"publisher\"", "\"principal\":\"someone-else\""))
        assertTrue(refusal().contains("does not grant 'publisher' publish"))
        registry.resolve("identity/activation-policy.json").delete()
        assertTrue(refusal().contains("does not grant"))
        policy(publishRule, default = "allow")
        assertTrue(refusal().contains("default must be"))
    }
}
