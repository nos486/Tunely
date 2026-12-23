package app.tunely.ipsec

import app.tunely.tunnel.BadPacketException
import app.tunely.tunnel.Bytes
import app.tunely.tunnel.getByte
import app.tunely.tunnel.getInt
import app.tunely.tunnel.getShort
import app.tunely.tunnel.hmac
import app.tunely.tunnel.putInt

/** A part of an IKE message. */
internal class Payload(val type: Int, val body: ByteArray)

/** The start of every IKE message, of either version. */
internal class IkeHeader(
    val initiatorSpi: ByteArray,
    val responderSpi: ByteArray,
    val next: Int,
    val version: Int,
    val exchange: Int,
    val flags: Int,
    val messageId: Int,
    val length: Int,
) {
    companion object {
        const val SIZE = 28

        fun parse(b: ByteArray, at: Int, length: Int): IkeHeader? {
            if (length < SIZE) return null
            val h = IkeHeader(
                b.copyOfRange(at, at + 8), b.copyOfRange(at + 8, at + 16), b.getByte(at + 16), b.getByte(at + 17),
                b.getByte(at + 18), b.getByte(at + 19), b.getInt(at + 20), b.getInt(at + 24),
            )
            return h.takeIf { it.length in SIZE..length }
        }
    }
}

internal fun ikeHeader(initiatorSpi: ByteArray, responderSpi: ByteArray, next: Int, version: Int, exchange: Int, flags: Int, messageId: Int, bodySize: Int): ByteArray =
    Bytes().add(initiatorSpi).add(responderSpi).byte(next).byte(version).byte(exchange).byte(flags).int(messageId).int(IkeHeader.SIZE + bodySize).done()

/** The payloads one after another, each naming the type of the next. */
internal fun join(payloads: List<Payload>, last: Int = 0): ByteArray = Bytes().also { b ->
    payloads.forEachIndexed { i, p ->
        b.byte(payloads.getOrNull(i + 1)?.type ?: last).byte(0).short(p.body.size + 4).add(p.body)
    }
}.done()

internal fun split(first: Int, b: ByteArray, from: Int = 0): List<Payload> {
    val list = mutableListOf<Payload>()
    var type = first
    var i = from
    while (type != 0) {
        if (i + 4 > b.size) throw BadPacketException("a damaged IKE message")
        val n = b.getShort(i + 2)
        if (n < 4 || i + n > b.size) throw BadPacketException("a damaged IKE message")
        list += Payload(type, b.copyOfRange(i + 4, i + n))
        type = b.getByte(i)
        i += n
    }
    return list
}

internal fun concat(vararg parts: ByteArray): ByteArray = Bytes().also { b -> parts.forEach { b.add(it) } }.done()

internal fun mac(algorithm: String, key: ByteArray, vararg parts: ByteArray): ByteArray = hmac(algorithm, key).run {
    parts.forEach { update(it) }
    doFinal()
}

internal fun int4(v: Int): ByteArray = ByteArray(4).also { it.putInt(0, v) }

internal fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }
