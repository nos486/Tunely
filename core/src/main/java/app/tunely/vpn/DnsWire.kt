package app.tunely.vpn

import java.io.ByteArrayOutputStream

/** The few parts of the DNS wire format (RFC 1035) that the DNS server needs. No Android here. */
object DnsWire {
    const val TYPE_A = 1
    const val TYPE_AAAA = 28
    /** How long an app may keep [refusal], in seconds. Short, for a site that is allowed after all. */
    private const val REFUSED_TTL = 60
    private const val TYPE_OPT = 41
    const val RCODE_OK = 0
    const val RCODE_SERVFAIL = 2
    const val RCODE_NXDOMAIN = 3

    fun id(msg: ByteArray): Int = u16(msg, 0)

    fun rcode(msg: ByteArray): Int = msg[3].toInt() and 0x0F

    /** True when the answer was cut to fit a UDP packet, so it must be asked again over TCP. */
    fun truncated(msg: ByteArray): Boolean = msg.size >= 4 && (msg[2].toInt() and 0x02) != 0

    /** A copy of [msg] with its transaction id set to [id]. */
    fun withId(msg: ByteArray, id: Int): ByteArray = msg.copyOf().also {
        it[0] = (id shr 8).toByte()
        it[1] = id.toByte()
    }

    /** "name|type|class" of the first question, lower case, or null if [msg] can't be read. */
    fun questionKey(msg: ByteArray): String? {
        if (msg.size < 12 || u16(msg, 4) < 1) return null
        val sb = StringBuilder()
        var i = 12
        while (true) {
            if (i >= msg.size) return null
            val len = msg[i].toInt() and 0xFF
            if (len == 0) { i++; break }
            if (len and 0xC0 != 0 || i + 1 + len > msg.size) return null
            if (sb.isNotEmpty()) sb.append('.')
            for (k in 1..len) sb.append((msg[i + k].toInt() and 0xFF).toChar().lowercaseChar())
            i += 1 + len
        }
        if (i + 4 > msg.size) return null
        return "$sb.|${u16(msg, i)}|${u16(msg, i + 2)}"
    }

    /** The smallest TTL in the answer and authority sections, in seconds, or null if there are no records. */
    fun minTtl(msg: ByteArray): Long? = try {
        var i = 12
        repeat(u16(msg, 4)) { i = skipName(msg, i) + 4 }
        val records = u16(msg, 6) + u16(msg, 8)
        var min: Long? = null
        repeat(records) {
            i = skipName(msg, i)
            val type = u16(msg, i)
            val ttl = ((u16(msg, i + 4).toLong() shl 16) or u16(msg, i + 6).toLong())
            val rdLen = u16(msg, i + 8)
            if (type != TYPE_OPT) min = minOf(min ?: ttl, ttl)
            i += 10 + rdLen
            if (i > msg.size) return null
        }
        min
    } catch (_: IndexOutOfBoundsException) {
        null
    }

    /** The A and AAAA addresses in the answer section, as text. */
    fun addresses(msg: ByteArray): List<String> = try {
        var i = 12
        repeat(u16(msg, 4)) { i = skipName(msg, i) + 4 }
        buildList {
            repeat(u16(msg, 6)) {
                i = skipName(msg, i)
                val type = u16(msg, i)
                val rdLen = u16(msg, i + 8)
                val at = i + 10
                if (type == TYPE_A && rdLen == 4) {
                    add((0 until 4).joinToString(".") { (msg[at + it].toInt() and 0xFF).toString() })
                } else if (type == TYPE_AAAA && rdLen == 16) {
                    add((0 until 8).joinToString(":") { Integer.toHexString(u16(msg, at + it * 2)) })
                }
                i = at + rdLen
            }
        }
    } catch (_: IndexOutOfBoundsException) {
        emptyList()
    }

    /** A standard query for [name], with recursion desired. */
    fun query(name: String, type: Int, id: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf((id shr 8).toByte(), id.toByte(), 0x01, 0x00, 0, 1, 0, 0, 0, 0, 0, 0))
        name.trimEnd('.').split('.').filter { it.isNotEmpty() }.forEach { label ->
            val b = label.toByteArray(Charsets.US_ASCII)
            require(b.size in 1..63) { "Bad name: $name" }
            out.write(b.size)
            out.write(b)
        }
        out.write(0)
        out.write(byteArrayOf((type shr 8).toByte(), type.toByte(), 0, 1))
        return out.toByteArray()
    }

    /** The type of the first question, or -1. */
    fun questionType(msg: ByteArray): Int = questionKey(msg)?.split('|')?.getOrNull(1)?.toIntOrNull() ?: -1

    /** A SERVFAIL answer to [query]: same id and question, no records. Empty if [query] has no header. */
    fun servfail(query: ByteArray): ByteArray = reply(query, RCODE_SERVFAIL)

    /** An answer to [query] with no records and [rcode] (NOERROR: "no such address"). */
    fun reply(query: ByteArray, rcode: Int): ByteArray {
        if (query.size < 12) return ByteArray(0)
        val end = try {
            var i = 12
            repeat(u16(query, 4)) { i = skipName(query, i) + 4 }
            if (i > query.size) 12 else i
        } catch (_: IndexOutOfBoundsException) {
            12
        }
        val out = query.copyOf(end)
        out[2] = ((query[2].toInt() and 0x79) or 0x80).toByte() // QR, keep opcode and RD
        out[3] = (0x80 or rcode).toByte() // RA, rcode
        val qd = if (end > 12) u16(query, 4) else 0
        out[4] = (qd shr 8).toByte(); out[5] = qd.toByte()
        for (k in 6 until 12) out[k] = 0
        return out
    }

    /** An answer to [query] with [addresses], which are of the type it asks for, good for [ttl] seconds. */
    fun answer(query: ByteArray, addresses: List<ByteArray>, ttl: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val head = reply(query, RCODE_OK)
        head[7] = addresses.size.toByte()
        out.write(head)
        for (a in addresses) {
            val type = if (a.size == 4) TYPE_A else TYPE_AAAA
            // The name is the question's, at byte 12.
            out.write(byteArrayOf(0xC0.toByte(), 12, 0, type.toByte(), 0, 1, 0, 0, (ttl shr 8).toByte(), ttl.toByte(), 0, a.size.toByte()))
            out.write(a)
        }
        return out.toByteArray()
    }

    /** The answer for a name that is blocked: an address where nothing is, so that nobody asks elsewhere or again. */
    fun refusal(query: ByteArray): ByteArray = when (questionType(query)) {
        TYPE_A -> answer(query, listOf(ByteArray(4)), REFUSED_TTL)
        TYPE_AAAA -> answer(query, listOf(ByteArray(16)), REFUSED_TTL)
        else -> reply(query, RCODE_OK)
    }

    /** The name in the first question, lower case, without the final dot. */
    fun questionName(msg: ByteArray): String? = questionKey(msg)?.substringBefore('|')?.trimEnd('.')

    private fun skipName(msg: ByteArray, start: Int): Int {
        var i = start
        while (true) {
            val len = msg[i].toInt() and 0xFF
            when {
                len == 0 -> return i + 1
                len and 0xC0 == 0xC0 -> return i + 2
                else -> i += 1 + len
            }
        }
    }

    private fun u16(b: ByteArray, i: Int): Int = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
}
