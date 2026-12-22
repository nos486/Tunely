package app.tunely.ikev2

import app.tunely.ipsec.Encryption
import app.tunely.ipsec.Integrity
import app.tunely.ipsec.Payload
import app.tunely.ipsec.Suite
import app.tunely.ipsec.concat
import app.tunely.ipsec.ikeHeader
import app.tunely.ipsec.join
import app.tunely.ipsec.mac
import app.tunely.ipsec.split
import app.tunely.tunnel.BadPacketException
import app.tunely.tunnel.Bytes
import app.tunely.tunnel.getByte
import app.tunely.tunnel.getShort
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** What both sides use: for IKE itself [prf] too, and [group] where there is a key exchange. */
internal class Choice(val suite: Suite, val prf: String, val group: Int, val number: Int, val spi: ByteArray, val transforms: List<Transform>)

internal class Transform(val type: Int, val id: Int, val keyBits: Int = 0)

/** Offers, and the reading of offers and choices (RFC 7296, 3.3). */
internal object Proposals {
    const val IKE = 1
    const val ESP = 3
    private const val ENCRYPTION = 1
    private const val PRF = 2
    private const val INTEGRITY = 3
    private const val GROUP = 4
    private const val LONG_NUMBERS = 5

    val GROUPS = listOf(14, 19, 20, 15, 16, 5, 2)
    private val AEAD = listOf(Transform(ENCRYPTION, 20, 256), Transform(ENCRYPTION, 20, 128), Transform(ENCRYPTION, 20, 192))
    private val BLOCK = listOf(Transform(ENCRYPTION, 12, 256), Transform(ENCRYPTION, 12, 128), Transform(ENCRYPTION, 12, 192), Transform(ENCRYPTION, 3))
    private val CHECKS = listOf(12, 14, 13, 2).map { Transform(INTEGRITY, it) }
    private val PRFS = listOf(5, 7, 6, 2).map { Transform(PRF, it) }

    fun ike(spi: ByteArray = ByteArray(0)): ByteArray {
        val rest = PRFS + GROUPS.map { Transform(GROUP, it) }
        return proposal(1, IKE, spi, BLOCK + CHECKS + rest, false) + proposal(2, IKE, spi, AEAD + rest, true)
    }

    /** With a [group], the keys come from a new exchange: in that one, or in another if the server says so. */
    fun esp(spi: ByteArray, group: Int = 0): ByteArray {
        val rest = (if (group == 0) listOf() else (listOf(group) + (GROUPS - group)).map { Transform(GROUP, it) }) + Transform(LONG_NUMBERS, 0)
        return proposal(1, ESP, spi, AEAD + rest, false) + proposal(2, ESP, spi, BLOCK + CHECKS + rest, true)
    }

    fun proposal(number: Int, protocol: Int, spi: ByteArray, transforms: List<Transform>, last: Boolean): ByteArray {
        val t = Bytes()
        transforms.forEachIndexed { i, x ->
            t.byte(if (i == transforms.lastIndex) 0 else 3).byte(0).short(if (x.keyBits == 0) 8 else 12).byte(x.type).byte(0).short(x.id)
            if (x.keyBits != 0) t.short(0x800E).short(x.keyBits)
        }
        val body = t.done()
        return Bytes().byte(if (last) 0 else 2).byte(0).short(8 + spi.size + body.size).byte(number).byte(protocol).byte(spi.size).byte(transforms.size).add(spi).add(body).done()
    }

    /** The first proposal in [sa] that has everything we need, reduced to one transform of each type. */
    fun choose(sa: ByteArray, protocol: Int, group: Int? = null): Choice? {
        for (p in split(2, sa)) {
            val b = p.body
            if (b.getByte(1) != protocol) continue
            val from = 4 + b.getByte(2)
            val offered = split(3, b, from).map { t ->
                Transform(t.body.getByte(0), t.body.getShort(2), if (t.body.size >= 8 && t.body.getShort(4) == 0x800E) t.body.getShort(6) else 0)
            }
            fun first(type: Int, known: (Transform) -> Boolean) = offered.firstOrNull { it.type == type && known(it) }
            val encryption = first(ENCRYPTION) { it.id in listOf(12, 20) && it.keyBits in listOf(128, 192, 256) || it.id == 3 } ?: continue
            val cipher = when (encryption.id) {
                20 -> Encryption.AES_GCM
                12 -> Encryption.AES_CBC
                else -> Encryption.TRIPLE_DES
            }
            val check = first(INTEGRITY) { integrity(it.id) != null }
            if (cipher != Encryption.AES_GCM && check == null) continue
            val prf = first(PRF) { prf(it.id) != null }
            if (protocol == IKE && prf == null) continue
            val groups = offered.filter { it.type == GROUP && it.id != 0 }
            val chosen = groups.firstOrNull { it.id == group } ?: groups.firstOrNull { it.id in GROUPS }
            if (groups.isNotEmpty() && chosen == null) continue
            val numbers = first(LONG_NUMBERS) { it.id == 0 }
            if (protocol == ESP && offered.any { it.type == LONG_NUMBERS } && numbers == null) continue
            return Choice(
                Suite(cipher, if (cipher == Encryption.TRIPLE_DES) 24 else encryption.keyBits / 8, check?.let { integrity(it.id) } ?: Integrity.SHA1),
                prf?.let { prf(it.id) }.orEmpty(), chosen?.id ?: 0, b.getByte(0), b.copyOfRange(4, from),
                listOfNotNull(encryption, prf, check.takeIf { cipher != Encryption.AES_GCM }, chosen, numbers),
            )
        }
        return null
    }

    private fun integrity(id: Int): Integrity? = when (id) {
        2 -> Integrity.SHA1
        12 -> Integrity.SHA256
        13 -> Integrity.SHA384
        14 -> Integrity.SHA512
        else -> null
    }

    private fun prf(id: Int): String? = when (id) {
        2 -> "HmacSHA1"
        5 -> "HmacSHA256"
        6 -> "HmacSHA384"
        7 -> "HmacSHA512"
        else -> null
    }
}

/** RFC 7296, 2.13: as much as needed, each part made from the one before. */
internal fun prfPlus(prf: String, key: ByteArray, seed: ByteArray, size: Int): ByteArray {
    var part = ByteArray(0)
    var all = ByteArray(0)
    var n = 1
    while (all.size < size) {
        part = mac(prf, key, part, seed, byteArrayOf(n++.toByte()))
        all += part
    }
    return all.copyOf(size)
}

/** One IKE connection's keys and message numbers. The server may replace it by another in time. */
internal class IkeSa(
    val choice: Choice,
    /** SPI of whoever began this one, and of the other. */
    val initiatorSpi: ByteArray,
    val responderSpi: ByteArray,
    val weBegan: Boolean,
    seed: ByteArray,
    nonces: ByteArray,
) {
    val forKeys: ByteArray
    /** For the proofs of who we are, ours and theirs. */
    val ourProof: ByteArray
    val theirProof: ByteArray
    private val ourCheck: ByteArray
    private val theirCheck: ByteArray
    private val ourKey: ByteArray
    private val theirKey: ByteArray

    var nextSend = 0
    var nextReceive = 0

    init {
        val suite = choice.suite
        val hash = mac(choice.prf, ByteArray(1)).size
        val sizes = listOf(hash, suite.integritySecret, suite.integritySecret, suite.cipherSecret, suite.cipherSecret, hash, hash)
        val all = prfPlus(choice.prf, seed, concat(nonces, initiatorSpi, responderSpi), sizes.sum())
        var at = 0
        val parts = sizes.map { n -> all.copyOfRange(at, at + n).also { at += n } }
        forKeys = parts[0]
        ourCheck = parts[if (weBegan) 1 else 2]
        theirCheck = parts[if (weBegan) 2 else 1]
        ourKey = parts[if (weBegan) 3 else 4]
        theirKey = parts[if (weBegan) 4 else 3]
        ourProof = parts[if (weBegan) 5 else 6]
        theirProof = parts[if (weBegan) 6 else 5]
    }

    private val gcm get() = choice.suite.cipher == Encryption.AES_GCM
    private val tag get() = if (gcm) 16 else choice.suite.integrity.tag

    fun seal(exchange: Int, answer: Boolean, id: Int, payloads: List<Payload>): ByteArray {
        val c = choice.suite.cipher
        val plain = join(payloads)
        val pad = if (gcm) 0 else (c.block - (plain.size + 1) % c.block) % c.block
        val data = plain + ByteArray(pad) + pad.toByte()
        val iv = ByteArray(c.iv).also { RANDOM.nextBytes(it) }
        val size = 4 + iv.size + data.size + tag
        val flags = (if (weBegan) FROM_INITIATOR else 0) or if (answer) ANSWER else 0
        val head = ikeHeader(initiatorSpi, responderSpi, ENCRYPTED, 0x20, exchange, flags, id, size) +
            Bytes().byte(payloads.firstOrNull()?.type ?: 0).byte(0).short(size).done()
        val key = SecretKeySpec(ourKey.copyOf(choice.suite.keyBytes), c.key)
        return Cipher.getInstance(c.jca).run {
            if (gcm) {
                init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, ourKey.copyOfRange(choice.suite.keyBytes, ourKey.size) + iv))
                updateAAD(head)
                concat(head, iv, doFinal(data))
            } else {
                init(Cipher.ENCRYPT_MODE, key, IvParameterSpec(iv))
                val m = concat(head, iv, doFinal(data))
                m + mac(choice.suite.integrity.mac, ourCheck, m).copyOf(tag)
            }
        }
    }

    /** Checks and decrypts [m], whose encrypted payload's data begins at [at]. */
    fun open(m: ByteArray, at: Int): ByteArray {
        val c = choice.suite.cipher
        if (m.size < at + c.iv + tag + 1) throw BadPacketException("a short IKE message")
        val iv = m.copyOfRange(at, at + c.iv)
        val key = SecretKeySpec(theirKey.copyOf(choice.suite.keyBytes), c.key)
        val data = Cipher.getInstance(c.jca).run {
            if (gcm) {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, theirKey.copyOfRange(choice.suite.keyBytes, theirKey.size) + iv))
                updateAAD(m, 0, at)
                try {
                    doFinal(m, at + c.iv, m.size - at - c.iv)
                } catch (_: Exception) {
                    throw BadPacketException("a damaged IKE message")
                }
            } else {
                val end = m.size - tag
                if (!MessageDigest.isEqual(mac(choice.suite.integrity.mac, theirCheck, m.copyOf(end)).copyOf(tag), m.copyOfRange(end, m.size)) || (end - at - c.iv) % c.block != 0) {
                    throw BadPacketException("a damaged IKE message")
                }
                init(Cipher.DECRYPT_MODE, key, IvParameterSpec(iv))
                doFinal(m, at + c.iv, end - at - c.iv)
            }
        }
        val pad = data.getByte(data.size - 1)
        if (pad + 1 > data.size) throw BadPacketException("a damaged IKE message")
        return data.copyOf(data.size - 1 - pad)
    }

    companion object {
        private val RANDOM = SecureRandom()
        const val ENCRYPTED = 46
        const val FRAGMENT = 53
        const val FROM_INITIATOR = 0x08
        const val ANSWER = 0x20
    }
}
