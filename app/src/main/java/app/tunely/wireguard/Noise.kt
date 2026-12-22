package app.tunely.wireguard

import app.tunely.tunnel.BadPacketException
import app.tunely.tunnel.ReplayWindow
import org.bouncycastle.crypto.digests.Blake2sDigest
import org.bouncycastle.crypto.macs.HMac
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.ParametersWithIV
import org.bouncycastle.math.ec.rfc7748.X25519
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom

/** The pieces of WireGuard's cryptography (Noise_IKpsk2_25519_ChaChaPoly_BLAKE2s). */
internal object Noise {
    private val random = SecureRandom()

    fun random(n: Int): ByteArray = ByteArray(n).also { random.nextBytes(it) }

    fun privateKey(): ByteArray = random(32)

    fun publicKey(private: ByteArray): ByteArray = ByteArray(32).also { X25519.scalarMultBase(private, 0, it, 0) }

    fun agree(private: ByteArray, public: ByteArray): ByteArray = ByteArray(32).also {
        if (!X25519.calculateAgreement(private, 0, public, 0, it, 0)) throw BadPacketException("a key that isn't valid")
    }

    fun hash(vararg parts: ByteArray): ByteArray = digest(Blake2sDigest(256), parts)

    /** A keyed hash of 16 bytes. */
    fun mac(key: ByteArray, vararg parts: ByteArray): ByteArray = digest(Blake2sDigest(key, 16, null, null), parts)

    private fun digest(d: Blake2sDigest, parts: Array<out ByteArray>): ByteArray {
        parts.forEach { d.update(it, 0, it.size) }
        return ByteArray(d.digestSize).also { d.doFinal(it, 0) }
    }

    private fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray = HMac(Blake2sDigest(256)).run {
        init(KeyParameter(key))
        parts.forEach { update(it, 0, it.size) }
        ByteArray(32).also { doFinal(it, 0) }
    }

    /** [n] new keys from the chaining key [chain] and something both sides know. */
    fun derive(chain: ByteArray, input: ByteArray, n: Int): List<ByteArray> {
        val secret = hmac(chain, input)
        val keys = mutableListOf<ByteArray>()
        for (i in 1..n) keys += hmac(secret, keys.lastOrNull() ?: ByteArray(0), byteArrayOf(i.toByte()))
        return keys
    }

    private fun nonce(counter: Long): ByteArray = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putInt(0).putLong(counter).array()

    fun seal(key: ByteArray, data: ByteArray, signed: ByteArray, nonce: ByteArray = nonce(0)): ByteArray = ChaCha20Poly1305().run {
        init(true, ParametersWithIV(KeyParameter(key), nonce))
        processAADBytes(signed, 0, signed.size)
        val out = ByteArray(data.size + 16)
        val n = processBytes(data, 0, data.size, out, 0)
        doFinal(out, n)
        out
    }

    fun open(key: ByteArray, data: ByteArray, signed: ByteArray, nonce: ByteArray = nonce(0)): ByteArray = ChaCha20Poly1305().run {
        if (data.size < 16) throw BadPacketException("a short message")
        init(false, ParametersWithIV(KeyParameter(key), nonce))
        processAADBytes(signed, 0, signed.size)
        val out = ByteArray(data.size - 16)
        try {
            val n = processBytes(data, 0, data.size, out, 0)
            doFinal(out, n)
        } catch (_: Exception) {
            throw BadPacketException("a damaged message")
        }
        out
    }

    /** XChaCha20-Poly1305, with its nonce of 24 bytes. WireGuard's cookies use it. */
    fun openX(key: ByteArray, data: ByteArray, signed: ByteArray, nonce: ByteArray): ByteArray =
        open(hChaCha(key, nonce), data, signed, ByteArray(4) + nonce.copyOfRange(16, 24))

    fun hChaCha(key: ByteArray, nonce: ByteArray): ByteArray {
        val x = IntArray(16)
        val b = ByteBuffer.wrap("expand 32-byte k".toByteArray() + key + nonce.copyOf(16)).order(ByteOrder.LITTLE_ENDIAN)
        for (i in x.indices) x[i] = b.int
        fun quarter(a: Int, b: Int, c: Int, d: Int) {
            x[a] += x[b]; x[d] = (x[d] xor x[a]).rotateLeft(16)
            x[c] += x[d]; x[b] = (x[b] xor x[c]).rotateLeft(12)
            x[a] += x[b]; x[d] = (x[d] xor x[a]).rotateLeft(8)
            x[c] += x[d]; x[b] = (x[b] xor x[c]).rotateLeft(7)
        }
        repeat(10) {
            for (i in 0..3) quarter(i, 4 + i, 8 + i, 12 + i)
            for (i in 0..3) quarter(i, 4 + (i + 1) % 4, 8 + (i + 2) % 4, 12 + (i + 3) % 4)
        }
        return ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN).also { out -> for (i in listOf(0, 1, 2, 3, 12, 13, 14, 15)) out.putInt(x[i]) }.array()
    }

    /** Keys for packets, for three minutes at most. */
    class Keys(val ownIndex: Int, val theirIndex: Int, sendKey: ByteArray, receiveKey: ByteArray, val made: Long) {
        private val sendKey = KeyParameter(sendKey)
        private val receiveKey = KeyParameter(receiveKey)
        private val sealing = ChaCha20Poly1305()
        private val opening = ChaCha20Poly1305()
        private val window = ReplayWindow()
        var sent = 0L
            private set

        /** Encrypts [length] bytes at [at] of [buf] where they are, and returns the number of the packet. */
        @Synchronized
        fun seal(buf: ByteArray, at: Int, length: Int): Long {
            val counter = sent++
            sealing.init(true, ParametersWithIV(sendKey, nonce(counter)))
            val n = sealing.processBytes(buf, at, length, buf, at)
            sealing.doFinal(buf, at + n)
            return counter
        }

        /** Decrypts [length] bytes, with the tag, where they are. */
        fun open(buf: ByteArray, at: Int, length: Int, counter: Long) {
            if (counter < 0 || counter >= Int.MAX_VALUE) throw BadPacketException("a packet with a wrong number")
            opening.init(false, ParametersWithIV(receiveKey, nonce(counter)))
            try {
                val n = opening.processBytes(buf, at, length, buf, at)
                opening.doFinal(buf, at + n)
            } catch (_: Exception) {
                throw BadPacketException("a damaged packet")
            }
            // The window counts from 1.
            if (!window.accept(counter.toInt() + 1)) throw BadPacketException("a repeated packet")
        }
    }

    fun same(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)
}
