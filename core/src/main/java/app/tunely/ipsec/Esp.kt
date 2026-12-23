package app.tunely.ipsec

import app.tunely.tunnel.BadPacketException
import app.tunely.tunnel.ReplayWindow
import app.tunely.tunnel.getByte
import app.tunely.tunnel.getInt
import app.tunely.tunnel.hmac
import app.tunely.tunnel.putInt
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** An encryption and a check, for packets or for IKE's own messages. */
data class Suite(val cipher: Encryption, val keyBytes: Int, val integrity: Integrity) {
    /** The secret bytes it takes: for the cipher (GCM's salt included), and for the check. */
    val cipherSecret get() = keyBytes + if (cipher == Encryption.AES_GCM) 4 else 0
    val integritySecret get() = if (cipher == Encryption.AES_GCM) 0 else integrity.keyBytes
    override fun toString() = when (cipher) {
        Encryption.TRIPLE_DES -> "3DES"
        Encryption.AES_CBC -> "AES-${keyBytes * 8}"
        Encryption.AES_GCM -> "AES-${keyBytes * 8}-GCM"
    } + if (cipher == Encryption.AES_GCM) "" else " with ${integrity.label}"
}

enum class Encryption(val block: Int, val iv: Int, val jca: String, val key: String) {
    TRIPLE_DES(8, 8, "DESede/CBC/NoPadding", "DESede"),
    AES_CBC(16, 16, "AES/CBC/NoPadding", "AES"),
    AES_GCM(4, 8, "AES/GCM/NoPadding", "AES"),
}

enum class Integrity(val label: String, val mac: String, val keyBytes: Int, val tag: Int) {
    MD5("MD5", "HmacMD5", 16, 12),
    SHA1("SHA-1", "HmacSHA1", 20, 12),
    SHA256("SHA-256", "HmacSHA256", 32, 16),
    SHA384("SHA-384", "HmacSHA384", 48, 24),
    SHA512("SHA-512", "HmacSHA512", 64, 32),
}

/** One direction of an ESP tunnel (RFC 4303): packets with number [spi], under one set of keys. */
class Esp(val spi: Int, val suite: Suite, secret: ByteArray) {
    private val gcm = suite.cipher == Encryption.AES_GCM
    private val key = SecretKeySpec(secret.copyOf(suite.keyBytes), suite.cipher.key)
    private val salt = secret.copyOfRange(suite.keyBytes, suite.cipherSecret)
    private val mac = if (gcm) null else hmac(suite.integrity.mac, secret.copyOfRange(suite.cipherSecret, suite.cipherSecret + suite.integritySecret))
    private val cipher = Cipher.getInstance(suite.cipher.jca)
    private val tag = if (gcm) 16 else suite.integrity.tag
    private val window = ReplayWindow()
    private var sequence = 0
    private val made = now()

    /** How long and for how many packets this has been in use. */
    val age get() = now() - made
    val worn get() = sequence.toLong() and 0xFFFFFFFFL > 0xF0000000L

    /** Bytes that [seal] needs in front of the data. */
    val headroom = 8 + suite.cipher.iv

    /**
     * Encrypts [length] bytes at [offset] of [buf], where they are, and returns the whole packet's
     * length; it starts [headroom] bytes earlier. Needs [TAILROOM] bytes after the data.
     */
    @Synchronized
    fun seal(buf: ByteArray, offset: Int, length: Int, nextHeader: Int): Int {
        val start = offset - headroom
        buf.putInt(start, spi)
        buf.putInt(start + 4, ++sequence)
        val pad = (suite.cipher.block - (length + 2) % suite.cipher.block) % suite.cipher.block
        for (i in 1..pad) buf[offset + length + i - 1] = i.toByte()
        buf[offset + length + pad] = pad.toByte()
        buf[offset + length + pad + 1] = nextHeader.toByte()
        val n = length + pad + 2
        if (gcm) {
            buf.putInt(start + 8, 0)
            buf.putInt(start + 12, sequence)
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, salt + buf.copyOfRange(start + 8, start + 16)))
            cipher.updateAAD(buf, start, 8)
            cipher.doFinal(buf, offset, n, buf, offset)
        } else {
            val iv = ByteArray(suite.cipher.iv).also { RANDOM.nextBytes(it) }
            iv.copyInto(buf, start + 8)
            cipher.init(Cipher.ENCRYPT_MODE, key, IvParameterSpec(iv))
            cipher.doFinal(buf, offset, n, buf, offset)
            mac!!.update(buf, start, headroom + n)
            mac.doFinal().copyInto(buf, offset + n, 0, tag)
        }
        return headroom + n + tag
    }

    /**
     * Checks and decrypts the packet of [length] bytes at [offset] of [buf], where it is. Returns
     * where its data is and puts what kind it is, the "next header", in [kind].
     */
    @Synchronized
    fun open(buf: ByteArray, offset: Int, length: Int): IntRange {
        val at = offset + headroom
        val n = length - headroom - tag
        if (n < suite.cipher.block || !gcm && n % suite.cipher.block != 0) throw BadPacketException("a packet of a wrong size")
        if (gcm) {
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, salt + buf.copyOfRange(offset + 8, offset + 16)))
            cipher.updateAAD(buf, offset, 8)
            try {
                cipher.doFinal(buf, at, n + tag, buf, at)
            } catch (_: Exception) {
                throw BadPacketException("a damaged packet")
            }
        } else {
            mac!!.update(buf, offset, headroom + n)
            if (!MessageDigest.isEqual(mac.doFinal().copyOf(tag), buf.copyOfRange(at + n, at + n + tag))) throw BadPacketException("a damaged packet")
            cipher.init(Cipher.DECRYPT_MODE, key, IvParameterSpec(buf, offset + 8, suite.cipher.iv))
            cipher.doFinal(buf, at, n, buf, at)
        }
        if (!window.accept(buf.getInt(offset + 4))) throw BadPacketException("a repeated packet")
        val pad = buf.getByte(at + n - 2)
        if (pad + 2 > n) throw BadPacketException("a damaged packet")
        kind = buf.getByte(at + n - 1)
        return at until at + n - 2 - pad
    }

    var kind = 0
        private set

    companion object {
        /** More than any padding and check. */
        const val TAILROOM = 64
        private val RANDOM = SecureRandom()
        private fun now() = System.nanoTime() / 1_000_000
    }
}
