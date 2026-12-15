package yggdrasil.hermod.opcua.ncmd

import java.util.Base64

/** Deterministic Ed25519 test key, built at run time so no key material is stored in the repository. */
object TestKeys {
    /** Base64 PKCS#8 encoding of the Ed25519 private key whose 32-byte seed is 1, 2, ..., 32. */
    fun seededPkcs8B64(): String {
        // PKCS#8 header for an Ed25519 private key, followed by the raw 32-byte seed.
        val header = byteArrayOf(0x30, 0x2e, 0x02, 0x01, 0x00, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x04, 0x22, 0x04, 0x20)
        val seed = ByteArray(32) { (it + 1).toByte() }
        return Base64.getEncoder().encodeToString(header + seed)
    }
}
