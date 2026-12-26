package app.tunely.vpn

import java.io.ByteArrayOutputStream
import java.net.Socket
import java.net.SocketTimeoutException

/** The first message of a TLS connection, which says the name of the site in the open. */
object TlsHello {
    /** A record's most, with its header. Chrome's first message is about 2 KB. */
    private const val MAX = 16 * 1024 + 5

    /** What the client sends first, up to the end of its first record, or what came in [waitMs]. */
    fun read(from: Socket, waitMs: Int): ByteArray {
        val input = from.getInputStream()
        val got = ByteArrayOutputStream()
        val buf = ByteArray(MAX)
        val until = System.nanoTime() + waitMs * 1_000_000L
        try {
            while (true) {
                val b = got.toByteArray()
                val want = if (b.size < 5) 5 else if (b[0].toInt() != 22) break else 5 + u16(b, 3)
                val left = ((until - System.nanoTime()) / 1_000_000).toInt()
                if (b.size >= want || want > MAX || left <= 0) break
                from.soTimeout = left
                val n = input.read(buf, 0, MAX - b.size)
                if (n < 0) break
                got.write(buf, 0, n)
            }
        } catch (_: SocketTimeoutException) {
        }
        from.soTimeout = 0
        return got.toByteArray()
    }

    /** The site's name in [record], or null if there is none to be read. */
    fun serverName(record: ByteArray): String? = try {
        // Record header, then the message's type (1: ClientHello) and length, version and random.
        if (record[0].toInt() != 22 || record[5].toInt() != 1) null
        else {
            var i = 5 + 4 + 2 + 32
            i += 1 + u8(record, i) // session
            i += 2 + u16(record, i) // ciphers
            i += 1 + u8(record, i) // compression
            val end = i + 2 + u16(record, i)
            i += 2
            var name: String? = null
            while (name == null && i + 4 <= end) {
                val length = u16(record, i + 2)
                // server_name: the list's length, then a type (0: host) and the name.
                if (u16(record, i) == 0 && u8(record, i + 6) == 0) name = String(record, i + 9, u16(record, i + 7), Charsets.US_ASCII)
                i += 4 + length
            }
            name?.lowercase()?.takeIf { it.isNotEmpty() }
        }
    } catch (_: IndexOutOfBoundsException) {
        null
    }

    private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xFF
    private fun u16(b: ByteArray, i: Int) = (u8(b, i) shl 8) or u8(b, i + 1)
}
