package yggdrasil.hermod.opcua.ncmd

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

/**
 * Signs an NCMD command so Heimdall can verify who sent it when it runs with
 * `REQUIRE_SIGNED_COMMAND` on (bifrost `docs/INTEGRATION.md`, "Three limits on that").
 *
 * Hermod implements the wire contract itself and imports no Bifrost code. The contract is:
 *  - the signature covers one string: group, edge, cmdId, metric name, value and data type, in that
 *    order, joined by U+001F; an absent field is written as U+0000 "null" U+0000;
 *  - the value is the text of the typed metric value (`1500.0` for a Double, `true` for a Boolean),
 *    which is how the edge renders the value it decodes;
 *  - the signature is Ed25519 over the UTF-8 bytes, base64-encoded, and travels with the principal name
 *    as the metric properties `sig` and `sub`.
 *
 * `CommandSignerTest` pins this against a vector Bifrost's own signer produced.
 *
 * @param principal the name Heimdall looks up in its trust anchor (`identity/authorized-keys.jsonl`).
 */
class CommandSigner(val principal: String, private val key: PrivateKey) {

    init {
        require(principal.isNotBlank()) { "command signer principal must not be blank" }
    }

    /** Base64 Ed25519 signature of the command's preimage. */
    fun sign(group: String, edge: String, cmdId: String, name: String, value: Any?, type: String): String {
        val s = Signature.getInstance("Ed25519")
        s.initSign(key)
        s.update(preimage(group, edge, cmdId, name, value?.toString(), type).toByteArray(StandardCharsets.UTF_8))
        return Base64.getEncoder().encodeToString(s.sign())
    }

    companion object {
        const val PRINCIPAL_ENV = "HERMOD_COMMAND_PRINCIPAL"
        const val KEY_FILE_ENV = "HERMOD_COMMAND_KEY_FILE"

        private const val SEP = '\u001F'
        private const val NULL_SENTINEL = "\u0000null\u0000"

        fun preimage(group: String?, edge: String?, cmdId: String?, name: String?, value: String?, type: String?): String =
            listOf(group, edge, cmdId, name, value, type).joinToString(SEP.toString()) { it ?: NULL_SENTINEL }

        /** Reads a key file holding a base64 PKCS#8 Ed25519 private key (the format Bifrost's tools write). */
        fun privateKey(file: Path): PrivateKey {
            val b64 = Files.readString(file, StandardCharsets.UTF_8).trim()
            return KeyFactory.getInstance("Ed25519").generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(b64)))
        }

        /**
         * The signer configured by [PRINCIPAL_ENV] and [KEY_FILE_ENV], or null when neither is set.
         * Setting only one of them is a configuration error: the worker must not start and then send
         * unsigned commands that a signing edge would refuse.
         */
        fun fromEnv(getenv: (String) -> String? = System::getenv): CommandSigner? {
            val principal = getenv(PRINCIPAL_ENV)?.takeIf { it.isNotBlank() }
            val keyFile = getenv(KEY_FILE_ENV)?.takeIf { it.isNotBlank() }
            if (principal == null && keyFile == null) return null
            check(principal != null && keyFile != null) {
                "$PRINCIPAL_ENV and $KEY_FILE_ENV must be set together (got " +
                    "${if (principal == null) "only $KEY_FILE_ENV" else "only $PRINCIPAL_ENV"})"
            }
            return CommandSigner(principal, privateKey(Path.of(keyFile)))
        }
    }
}
