package app.tunely.openvpn

import app.tunely.tunnel.VpnConfigException
import org.bouncycastle.crypto.engines.BlowfishEngine
import org.bouncycastle.crypto.engines.ChaCha7539Engine
import org.bouncycastle.crypto.macs.Poly1305
import org.bouncycastle.crypto.modes.CBCBlockCipher
import org.bouncycastle.crypto.paddings.PaddedBufferedBlockCipher
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.ParametersWithIV
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** A packet that is damaged, forged or a repeat. Dropped, like OpenVPN does. */
class BadPacketException(message: String) : Exception(message)

/** An HMAC, by OpenVPN's name for its digest. */
enum class Digest(val mac: String, val size: Int) {
    NONE("", 0), MD5("HmacMD5", 16), SHA1("HmacSHA1", 20), SHA224("HmacSHA224", 28),
    SHA256("HmacSHA256", 32), SHA384("HmacSHA384", 48), SHA512("HmacSHA512", 64);

    companion object {
        fun of(name: String): Digest? {
            val n = name.uppercase().removePrefix("RSA-").replace("SHA-", "SHA")
            return entries.firstOrNull { it.name == n }
        }
    }
}

fun hmac(algorithm: String, key: ByteArray): Mac = Mac.getInstance(algorithm).apply { init(SecretKeySpec(key, algorithm)) }

fun ByteArray.putInt(at: Int, v: Int) {
    this[at] = (v ushr 24).toByte()
    this[at + 1] = (v ushr 16).toByte()
    this[at + 2] = (v ushr 8).toByte()
    this[at + 3] = v.toByte()
}

fun ByteArray.getInt(at: Int): Int =
    (this[at].toInt() and 0xFF shl 24) or (this[at + 1].toInt() and 0xFF shl 16) or
        (this[at + 2].toInt() and 0xFF shl 8) or (this[at + 3].toInt() and 0xFF)

/** Refuses packets seen before, and those too old to tell. */
class ReplayWindow {
    private var highest = 0L
    private val seen = LongArray(SIZE / 64)

    /** Accepts [id] (unsigned) once. */
    fun accept(id: Int): Boolean {
        val n = id.toLong() and 0xFFFFFFFFL
        if (n == 0L) return false
        if (n > highest) {
            if (n - highest >= SIZE) seen.fill(0) else for (i in highest + 1..n) clear(i)
            highest = n
        } else if (highest - n >= SIZE || get(n)) {
            return false
        }
        val i = (n % SIZE).toInt()
        seen[i shr 6] = seen[i shr 6] or (1L shl (i and 63))
        return true
    }

    private fun get(n: Long): Boolean = (n % SIZE).toInt().let { seen[it shr 6] ushr (it and 63) and 1L == 1L }
    private fun clear(n: Long) = (n % SIZE).toInt().let { seen[it shr 6] = seen[it shr 6] and (1L shl (it and 63)).inv() }

    private companion object {
        const val SIZE = 2048
    }
}

/** The TLS 1.0 pseudorandom function, which OpenVPN derives its keys with. */
fun prf(secret: ByteArray, label: String, seed: ByteArray, size: Int): ByteArray {
    val full = label.toByteArray(Charsets.US_ASCII) + seed
    val half = (secret.size + 1) / 2
    val out = ByteArray(size)
    fun mix(algorithm: String, key: ByteArray) {
        val mac = hmac(algorithm, key)
        var a = mac.doFinal(full)
        var done = 0
        while (done < size) {
            mac.update(a)
            val block = mac.doFinal(full)
            for (i in 0 until minOf(block.size, size - done)) out[done + i] = (out[done + i].toInt() xor block[i].toInt()).toByte()
            done += block.size
            a = mac.doFinal(a)
        }
    }
    mix("HmacMD5", secret.copyOfRange(0, half))
    mix("HmacSHA1", secret.copyOfRange(secret.size - half, secret.size))
    return out
}

// ---- The control channel's own protection: tls-auth and tls-crypt ----

/**
 * Seals and opens control packets. A plain one is: opcode and key id (1), our session id (8), rest.
 */
interface ControlWrap {
    fun seal(packet: ByteArray): ByteArray

    /** The plain packet, or [BadPacketException]. */
    fun open(packet: ByteArray): ByteArray

    /** Sent after a sealed packet that opens a connection (tls-crypt-v2), or null. */
    val trailer: ByteArray? get() = null

    companion object {
        const val HEAD = 9

        fun of(config: OvpnConfig): ControlWrap = when (config.wrap) {
            OvpnConfig.Wrap.NONE -> PlainWrap
            OvpnConfig.Wrap.TLS_AUTH -> {
                val digest = Digest.of(config.auth)?.takeIf { it != Digest.NONE }
                    ?: throw VpnConfigException("This file has a tls-auth key but no \"auth\" digest to use it with")
                TlsAuthWrap(staticKey(config.wrapKey), digest, config.keyDirection)
            }
            OvpnConfig.Wrap.TLS_CRYPT -> TlsCryptWrap(staticKey(config.wrapKey))
            OvpnConfig.Wrap.TLS_CRYPT_V2 -> {
                val raw = pem(config.wrapKey, "OpenVPN tls-crypt-v2 client key")
                if (raw == null || raw.size <= KEY) throw VpnConfigException("The tls-crypt-v2 key in this file is damaged")
                TlsCryptWrap(raw.copyOf(KEY), raw.copyOfRange(KEY, raw.size))
            }
        }

        private const val KEY = 256

        /** An "OpenVPN Static key V1" file: 256 bytes in hex. */
        private fun staticKey(text: String): ByteArray {
            val hex = text.lines().map { it.trim() }
                .filter { it.isNotEmpty() && it[0] != '#' && it[0] != ';' && !it.startsWith("-----") }
                .joinToString("").filterNot { it.isWhitespace() }
            val bytes = runCatching { hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray() }.getOrNull()
            if (bytes == null || bytes.size != KEY) throw VpnConfigException("The tls-auth or tls-crypt key in this file is damaged")
            return bytes
        }
    }
}

/** The base64 body of the PEM block called [name], or null. */
internal fun pem(text: String, name: String): ByteArray? {
    val body = text.substringAfter("-----BEGIN $name-----", "").substringBefore("-----END", "")
    if (body.isBlank()) return null
    return runCatching { Base64.getMimeDecoder().decode(body.trim()) }.getOrNull()
}

private object PlainWrap : ControlWrap {
    override fun seal(packet: ByteArray) = packet
    override fun open(packet: ByteArray) = packet
}

/** Numbers our packets, and checks the server's. */
private class PacketTimes(first: Int = 1) {
    private var next = first
    private val time = (System.currentTimeMillis() / 1000).toInt()
    private var theirTime = 0L
    private var window = ReplayWindow()

    fun write(to: ByteArray, at: Int) {
        to.putInt(at, next++)
        to.putInt(at + 4, time)
    }

    fun check(from: ByteArray, at: Int) {
        val t = from.getInt(at + 4).toLong() and 0xFFFFFFFFL
        if (t > theirTime) {
            theirTime = t
            window = ReplayWindow()
        }
        if (t < theirTime || !window.accept(from.getInt(at))) throw BadPacketException("repeated control packet")
    }
}

private class TlsAuthWrap(key: ByteArray, private val digest: Digest, direction: Int) : ControlWrap {
    private fun part(key: ByteArray, n: Int) = hmac(digest.mac, key.copyOfRange(n * 128 + 64, n * 128 + 64 + digest.size))
    private val out = part(key, if (direction == 1) 1 else 0)
    private val into = part(key, if (direction == 0) 1 else 0)
    private val times = PacketTimes()

    override fun seal(packet: ByteArray): ByteArray {
        val n = digest.size
        val sealed = ByteArray(packet.size + n + 8)
        packet.copyInto(sealed, 0, 0, ControlWrap.HEAD)
        times.write(sealed, ControlWrap.HEAD + n)
        packet.copyInto(sealed, ControlWrap.HEAD + n + 8, ControlWrap.HEAD)
        tag(out, sealed).copyInto(sealed, ControlWrap.HEAD)
        return sealed
    }

    private fun tag(mac: Mac, p: ByteArray): ByteArray {
        val at = ControlWrap.HEAD + digest.size
        mac.update(p, at, 8)
        mac.update(p, 0, ControlWrap.HEAD)
        mac.update(p, at + 8, p.size - at - 8)
        return mac.doFinal()
    }

    override fun open(packet: ByteArray): ByteArray {
        val at = ControlWrap.HEAD + digest.size
        if (packet.size < at + 8) throw BadPacketException("short control packet")
        if (!MessageDigest.isEqual(tag(into, packet), packet.copyOfRange(ControlWrap.HEAD, at))) {
            throw BadPacketException("control packet with a wrong signature")
        }
        times.check(packet, at)
        return packet.copyOf(ControlWrap.HEAD) + packet.copyOfRange(at + 8, packet.size)
    }
}

private class TlsCryptWrap(key: ByteArray, override val trailer: ByteArray? = null) : ControlWrap {
    // The client sends with the second half of the key and receives with the first.
    private val outKey = SecretKeySpec(key.copyOfRange(128, 160), "AES")
    private val outMac = hmac("HmacSHA256", key.copyOfRange(192, 224))
    private val inKey = SecretKeySpec(key.copyOfRange(0, 32), "AES")
    private val inMac = hmac("HmacSHA256", key.copyOfRange(64, 96))

    // With tls-crypt-v2, this first number tells the server we can repeat the client key on request.
    private val times = PacketTimes(if (trailer != null) 0x0F000001 else 1)

    private fun ctr(mode: Int, key: SecretKeySpec, tag: ByteArray, data: ByteArray, from: Int): ByteArray =
        Cipher.getInstance("AES/CTR/NoPadding").run {
            init(mode, key, IvParameterSpec(tag, 0, 16))
            doFinal(data, from, data.size - from)
        }

    override fun seal(packet: ByteArray): ByteArray {
        val head = ByteArray(PLAIN)
        packet.copyInto(head, 0, 0, ControlWrap.HEAD)
        times.write(head, ControlWrap.HEAD)
        outMac.update(head)
        outMac.update(packet, ControlWrap.HEAD, packet.size - ControlWrap.HEAD)
        val tag = outMac.doFinal()
        return head + tag + ctr(Cipher.ENCRYPT_MODE, outKey, tag, packet, ControlWrap.HEAD)
    }

    override fun open(packet: ByteArray): ByteArray {
        if (packet.size < PLAIN + TAG) throw BadPacketException("short control packet")
        val tag = packet.copyOfRange(PLAIN, PLAIN + TAG)
        val body = ctr(Cipher.DECRYPT_MODE, inKey, tag, packet, PLAIN + TAG)
        inMac.update(packet, 0, PLAIN)
        if (!MessageDigest.isEqual(inMac.doFinal(body), tag)) throw BadPacketException("control packet with a wrong signature")
        times.check(packet, ControlWrap.HEAD)
        return packet.copyOf(ControlWrap.HEAD) + body
    }

    private companion object {
        const val PLAIN = ControlWrap.HEAD + 8
        const val TAG = 32
    }
}

// ---- The data channel ----

/** The keys for one direction, as the key exchange derives them: 64 bytes each, used from the start. */
class DirectionKeys(val cipher: ByteArray, val hmac: ByteArray)

/**
 * Seals and opens data packets for one direction of one key. Used by one thread at a time.
 * "Head" is what goes in front unencrypted: the opcode, and with it the peer id.
 */
interface DataCipher {
    /** Bytes that [seal] puts before the data, after the head. */
    val before: Int

    /** Bytes that [seal] may add after the data. */
    val after: Int

    /**
     * Seals [length] bytes at [at] of [buf], in place, with number [id]. The head is the [head] bytes
     * ending [before] bytes ahead of the data. Returns how many bytes follow the head.
     */
    fun seal(buf: ByteArray, at: Int, length: Int, head: Int, id: Int): Int

    /** Opens the [length] bytes at [at], which follow a head of [head] bytes. Returns the data and sets [lastId]. */
    fun open(buf: ByteArray, at: Int, length: Int, head: Int): IntRange
    val lastId: Int

    companion object {
        private val sizes = mapOf(
            "AES-128-GCM" to 16, "AES-192-GCM" to 24, "AES-256-GCM" to 32, "CHACHA20-POLY1305" to 32,
            "AES-128-CBC" to 16, "AES-192-CBC" to 24, "AES-256-CBC" to 32, "BF-CBC" to 16,
        )

        fun supported(name: String): Boolean = name.uppercase() in sizes

        /** Cipher blocks of 64 bits wear a key out quickly, so OpenVPN changes it after 64 MB. */
        fun smallBlocks(name: String): Boolean = name.uppercase() == "BF-CBC"

        fun create(name: String, digest: Digest, keys: DirectionKeys): DataCipher {
            val n = name.uppercase()
            val key = keys.cipher.copyOf(sizes[n] ?: throw VpnConfigException("The server wants the cipher $name, which Tunely doesn't support"))
            return when {
                n.endsWith("-GCM") -> GcmCipher(key, keys.hmac.copyOf(8))
                n == "CHACHA20-POLY1305" -> ChaChaCipher(key, keys.hmac.copyOf(8))
                n == "BF-CBC" -> HmacCipher(BlowfishCbc(key), digest, keys.hmac)
                else -> HmacCipher(AesCbc(key), digest, keys.hmac)
            }
        }
    }
}

private const val ID = 4
private const val TAG = 16

/** On the wire: number (4), tag (16), data. The number and a secret part make the nonce. */
private abstract class AeadCipher(private val salt: ByteArray) : DataCipher {
    override val before = ID + TAG
    override val after = TAG
    override var lastId = 0
        protected set
    protected val nonce = ByteArray(12)

    protected fun setNonce(id: Int) {
        nonce.putInt(0, id)
        salt.copyInto(nonce, 4)
    }

    /** Encrypts in place and puts the tag right after the data. */
    protected abstract fun encrypt(buf: ByteArray, at: Int, length: Int, aadAt: Int, aadLength: Int)

    /** Decrypts in place; the tag is right after the data. */
    protected abstract fun decrypt(buf: ByteArray, at: Int, length: Int, aadAt: Int, aadLength: Int)

    override fun seal(buf: ByteArray, at: Int, length: Int, head: Int, id: Int): Int {
        setNonce(id)
        // The head and number are signed too, and lie next to each other once the tag's place is skipped.
        val start = at - before
        buf.putInt(start, id)
        encrypt(buf, at, length, start - head, head + ID)
        buf.copyInto(buf, at - TAG, at + length, at + length + TAG)
        return before + length
    }

    override fun open(buf: ByteArray, at: Int, length: Int, head: Int): IntRange {
        val n = length - before
        if (n <= 0) throw BadPacketException("short data packet")
        lastId = buf.getInt(at)
        setNonce(lastId)
        val data = at + before
        if (data + n + TAG > buf.size) throw BadPacketException("data packet too long")
        buf.copyInto(buf, data + n, at + ID, at + before)
        decrypt(buf, data, n, at - head, head + ID)
        return data until data + n
    }
}

private class GcmCipher(key: ByteArray, salt: ByteArray) : AeadCipher(salt) {
    private val key = SecretKeySpec(key, "AES")
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")

    private fun run(mode: Int, buf: ByteArray, at: Int, length: Int, aadAt: Int, aadLength: Int) {
        cipher.init(mode, key, GCMParameterSpec(TAG * 8, nonce))
        cipher.updateAAD(buf, aadAt, aadLength)
        cipher.doFinal(buf, at, length, buf, at)
    }

    override fun encrypt(buf: ByteArray, at: Int, length: Int, aadAt: Int, aadLength: Int) =
        run(Cipher.ENCRYPT_MODE, buf, at, length, aadAt, aadLength)

    override fun decrypt(buf: ByteArray, at: Int, length: Int, aadAt: Int, aadLength: Int) = try {
        run(Cipher.DECRYPT_MODE, buf, at, length + TAG, aadAt, aadLength)
    } catch (_: javax.crypto.AEADBadTagException) {
        throw BadPacketException("data packet with a wrong signature")
    }
}

/** ChaCha20-Poly1305 (RFC 8439) from BouncyCastle: Android has its own only from version 9 on. */
private class ChaChaCipher(key: ByteArray, salt: ByteArray) : AeadCipher(salt) {
    private val key = KeyParameter(key)
    private val engine = ChaCha7539Engine()
    private val poly = Poly1305()
    private val block = ByteArray(64)
    private val tag = ByteArray(TAG)

    private fun begin() {
        engine.init(true, ParametersWithIV(key, nonce))
        block.fill(0)
        engine.processBytes(block, 0, 64, block, 0)
        poly.init(KeyParameter(block, 0, 32))
    }

    private fun sign(buf: ByteArray, at: Int, length: Int, aadAt: Int, aadLength: Int) {
        fun add(from: Int, n: Int) {
            poly.update(buf, from, n)
            if (n % 16 != 0) poly.update(ZEROS, 0, 16 - n % 16)
        }
        add(aadAt, aadLength)
        add(at, length)
        val sizes = ByteBuffer.allocate(16).order(java.nio.ByteOrder.LITTLE_ENDIAN).putLong(aadLength.toLong()).putLong(length.toLong()).array()
        poly.update(sizes, 0, 16)
        poly.doFinal(tag, 0)
    }

    override fun encrypt(buf: ByteArray, at: Int, length: Int, aadAt: Int, aadLength: Int) {
        begin()
        engine.processBytes(buf, at, length, buf, at)
        sign(buf, at, length, aadAt, aadLength)
        tag.copyInto(buf, at + length)
    }

    override fun decrypt(buf: ByteArray, at: Int, length: Int, aadAt: Int, aadLength: Int) {
        begin()
        sign(buf, at, length, aadAt, aadLength)
        if (!MessageDigest.isEqual(tag, buf.copyOfRange(at + length, at + length + TAG))) throw BadPacketException("data packet with a wrong signature")
        engine.processBytes(buf, at, length, buf, at)
    }

    private companion object {
        val ZEROS = ByteArray(16)
    }
}

/** A block cipher in CBC mode with PKCS#7 padding. */
private interface Cbc {
    val block: Int
    fun run(encrypt: Boolean, iv: ByteArray, data: ByteArray, at: Int, length: Int): ByteArray
}

private class AesCbc(key: ByteArray) : Cbc {
    override val block = 16
    private val key = SecretKeySpec(key, "AES")
    private val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
    override fun run(encrypt: Boolean, iv: ByteArray, data: ByteArray, at: Int, length: Int): ByteArray {
        cipher.init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, key, IvParameterSpec(iv))
        return cipher.doFinal(data, at, length)
    }
}

private class BlowfishCbc(key: ByteArray) : Cbc {
    override val block = 8
    private val key = KeyParameter(key)
    private val cipher = PaddedBufferedBlockCipher(CBCBlockCipher.newInstance(BlowfishEngine()))
    override fun run(encrypt: Boolean, iv: ByteArray, data: ByteArray, at: Int, length: Int): ByteArray {
        cipher.init(encrypt, ParametersWithIV(key, iv))
        val out = ByteArray(cipher.getOutputSize(length))
        val n = cipher.processBytes(data, at, length, out, 0)
        return out.copyOf(n + cipher.doFinal(out, n))
    }
}

/** On the wire: HMAC, IV, then number (4) and data encrypted together. The HMAC covers what follows it. */
private class HmacCipher(private val cbc: Cbc, private val digest: Digest, hmacKey: ByteArray) : DataCipher {
    private val mac: Mac? = if (digest == Digest.NONE) null else hmac(digest.mac, hmacKey.copyOf(digest.size))
    private val random = SecureRandom()
    override val before = digest.size + cbc.block + ID
    override val after = cbc.block
    override var lastId = 0
        private set

    override fun seal(buf: ByteArray, at: Int, length: Int, head: Int, id: Int): Int {
        val iv = ByteArray(cbc.block).also(random::nextBytes)
        buf.putInt(at - ID, id)
        val sealed = cbc.run(true, iv, buf, at - ID, length + ID)
        val start = at - before
        iv.copyInto(buf, start + digest.size)
        sealed.copyInto(buf, start + digest.size + iv.size)
        val signed = iv.size + sealed.size
        mac?.let {
            it.update(buf, start + digest.size, signed)
            it.doFinal(buf, start)
        }
        return digest.size + signed
    }

    override fun open(buf: ByteArray, at: Int, length: Int, head: Int): IntRange {
        val signed = length - digest.size
        val sealed = signed - cbc.block
        if (sealed <= 0 || sealed % cbc.block != 0) throw BadPacketException("data packet of a wrong length")
        mac?.let {
            it.update(buf, at + digest.size, signed)
            if (!MessageDigest.isEqual(it.doFinal(), buf.copyOfRange(at, at + digest.size))) throw BadPacketException("data packet with a wrong signature")
        }
        val ivAt = at + digest.size
        val plain = try {
            cbc.run(false, buf.copyOfRange(ivAt, ivAt + cbc.block), buf, ivAt + cbc.block, sealed)
        } catch (e: Exception) {
            throw BadPacketException("data packet that can't be read (${e.message})")
        }
        if (plain.size <= ID) throw BadPacketException("short data packet")
        lastId = plain.getInt(0)
        plain.copyInto(buf, at, ID)
        return at until at + plain.size - ID
    }
}
