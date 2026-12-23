package app.tunely.tunnel

import java.io.ByteArrayOutputStream
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** A packet that is damaged, forged or a repeat. It is dropped, and the tunnel goes on. */
class BadPacketException(message: String) : Exception(message)

fun hmac(algorithm: String, key: ByteArray): Mac = Mac.getInstance(algorithm).apply { init(SecretKeySpec(key, algorithm)) }

fun ByteArray.putShort(at: Int, v: Int) {
    this[at] = (v ushr 8).toByte()
    this[at + 1] = v.toByte()
}

fun ByteArray.getShort(at: Int): Int = (this[at].toInt() and 0xFF shl 8) or (this[at + 1].toInt() and 0xFF)

fun ByteArray.getByte(at: Int): Int = this[at].toInt() and 0xFF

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

/** Puts a message together, numbers in network order. */
class Bytes {
    private val out = ByteArrayOutputStream()
    val size: Int get() = out.size()
    fun byte(v: Int) = apply { out.write(v) }
    fun short(v: Int) = byte(v ushr 8).byte(v)
    fun int(v: Int) = short(v ushr 16).short(v)
    fun add(b: ByteArray) = apply { out.write(b, 0, b.size) }
    fun done(): ByteArray = out.toByteArray()
}
