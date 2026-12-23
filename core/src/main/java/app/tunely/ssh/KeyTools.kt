package app.tunely.ssh

import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64

object KeyTools {
    /** The algorithm name at the start of an SSH public key blob, e.g. "ssh-ed25519". */
    fun blobType(blob: ByteArray): String = try {
        val len = ByteBuffer.wrap(blob, 0, 4).int
        String(blob, 4, len, Charsets.US_ASCII)
    } catch (_: Exception) {
        "unknown"
    }

    fun fingerprint(blob: ByteArray): String =
        "SHA256:" + Base64.getEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(blob))

    fun fingerprintOfBase64(b64: String): String =
        try { fingerprint(Base64.getDecoder().decode(b64)) } catch (_: Exception) { "?" }

    fun typeName(t: Int): String = when (t) {
        KeyPair.RSA -> "RSA"
        KeyPair.DSA -> "DSA"
        KeyPair.ECDSA -> "ECDSA"
        KeyPair.ED25519 -> "Ed25519"
        KeyPair.ED448 -> "Ed448"
        else -> "Unknown"
    }

    data class KeyInfo(
        val type: String,
        val encrypted: Boolean,
        val unlocked: Boolean,
        val publicLine: String?,
        val fingerprint: String?,
    )

    /** Reads a private key. Throws if it is not a key JSch understands. */
    fun inspect(privateKey: String, passphrase: String, comment: String): KeyInfo {
        val kp = KeyPair.load(JSch(), privateKey.trim().toByteArray(), null)
        try {
            val type = typeName(kp.keyType)
            val encrypted = kp.isEncrypted
            val unlocked = !encrypted || (passphrase.isNotEmpty() && kp.decrypt(passphrase.toByteArray()))
            if (!unlocked) return KeyInfo(type, encrypted, false, null, null)
            val blob: ByteArray? = kp.publicKeyBlob
            val out = ByteArrayOutputStream()
            kp.writePublicKey(out, comment)
            val line = out.toString("UTF-8").trim()
            return KeyInfo(type, encrypted, true, line, blob?.let { fingerprint(it) })
        } finally {
            kp.dispose()
        }
    }

    data class Generated(val privateKey: String, val publicLine: String, val type: String)

    /** Ed25519 where the device supports it, RSA 3072 otherwise. */
    fun generate(comment: String): Generated {
        val jsch = JSch()
        var last: Exception? = null
        for ((type, size) in listOf(KeyPair.ED25519 to 256, KeyPair.RSA to 3072)) {
            try {
                val kp = KeyPair.genKeyPair(jsch, type, size)
                val prvOut = ByteArrayOutputStream()
                kp.writePrivateKey(prvOut)
                val pubOut = ByteArrayOutputStream()
                kp.writePublicKey(pubOut, comment)
                kp.dispose()
                val prv = prvOut.toString("UTF-8")
                // Make sure what we wrote can be read back before handing it out.
                KeyPair.load(jsch, prv.toByteArray(), null).dispose()
                return Generated(prv, pubOut.toString("UTF-8").trim(), typeName(type))
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: IllegalStateException("Key generation failed")
    }
}
