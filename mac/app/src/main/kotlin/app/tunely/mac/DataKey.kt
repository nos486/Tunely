package app.tunely.mac

import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The key for the saved connections, kept in the login keychain. It is made on first use. */
class KeychainKey(
    /** What the key protects. While it exists, a missing key is an error: a new one could not open it. */
    private val vault: File,
    private val command: (args: Array<String>, input: String) -> Finished = { args, input -> run(*args, input = input) },
) {
    @get:Synchronized
    val bytes: ByteArray by lazy {
        val found = command(arrayOf(SECURITY, "find-generic-password", "-a", ACCOUNT, "-s", SERVICE, "-w"), "")
        when {
            found.code == 0 -> Base64.getDecoder().decode(found.output)
            found.code != NOT_FOUND -> throw IOException("The keychain did not give Tunely its key: ${found.output.take(200)}")
            vault.exists() -> throw IOException("Tunely's key is not in the keychain any more")
            else -> create()
        }
    }

    private fun create(): ByteArray {
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val text = Base64.getEncoder().encodeToString(key)
        // Its commands come from the input, so the key is never an argument that other programs can see.
        val made = command(arrayOf(SECURITY, "-i"), "add-generic-password -a \"$ACCOUNT\" -s \"$SERVICE\" -w \"$text\"\n")
        // In this mode it reports success whatever happens, so look.
        val check = command(arrayOf(SECURITY, "find-generic-password", "-a", ACCOUNT, "-s", SERVICE, "-w"), "")
        if (check.code != 0 || check.output != text) throw IOException("The keychain did not save Tunely's key: ${made.output.take(200)}")
        return key
    }

    private companion object {
        const val SECURITY = "/usr/bin/security"
        const val ACCOUNT = "Tunely"
        const val SERVICE = "Tunely saved connections"
        /** errSecItemNotFound, as an exit code. */
        const val NOT_FOUND = 44
    }
}

/** AES-256-GCM. The result is the nonce's length, the nonce, and the sealed data. */
class SecretBox(private val key: () -> ByteArray) {
    fun encrypt(plain: ByteArray): ByteArray {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance(TRANSFORM).apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key(), "AES"), GCMParameterSpec(128, iv)) }
        return byteArrayOf(iv.size.toByte()) + iv + c.doFinal(plain)
    }

    fun decrypt(data: ByteArray): ByteArray {
        val n = data[0].toInt()
        val c = Cipher.getInstance(TRANSFORM).apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(key(), "AES"), GCMParameterSpec(128, data, 1, n)) }
        return c.doFinal(data, 1 + n, data.size - 1 - n)
    }

    private companion object {
        const val TRANSFORM = "AES/GCM/NoPadding"
    }
}
