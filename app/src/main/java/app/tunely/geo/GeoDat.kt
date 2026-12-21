package app.tunely.geo

import java.io.IOException

/**
 * Reads v2ray/Xray geoip.dat and geosite.dat (protobuf) far enough to pull one country's entries.
 *
 * geoip.dat:   GeoIPList   { repeated GeoIP entry = 1 }   GeoIP   { string country_code = 1; repeated CIDR cidr = 2 }
 *              CIDR        { bytes ip = 1; uint32 prefix = 2 }
 * geosite.dat: GeoSiteList { repeated GeoSite entry = 1 } GeoSite { string country_code = 1; repeated Domain domain = 2 }
 *              Domain      { Type type = 1 (0 keyword, 1 regex, 2 domain, 3 full); string value = 2 }
 */
object GeoDat {
    /** "1.2.3.0/24" style CIDRs of [code] (case ignored), IPv4 and IPv6. */
    fun cidrs(dat: ByteArray, code: String): List<String> {
        val out = ArrayList<String>()
        forEntry(dat, code) { r ->
            while (r.more()) {
                val (field, wire) = r.tag()
                if (field == 2 && wire == 2) {
                    val c = r.sub()
                    var ip: ByteArray? = null
                    var prefix = 0
                    while (c.more()) {
                        val (f, w) = c.tag()
                        when {
                            f == 1 && w == 2 -> ip = c.bytes()
                            f == 2 && w == 0 -> prefix = c.varint().toInt()
                            else -> c.skip(w)
                        }
                    }
                    val a = ip ?: continue
                    if (a.size == 4) out += a.joinToString(".") { (it.toInt() and 0xFF).toString() } + "/$prefix"
                    else if (a.size == 16) out += (0 until 8).joinToString(":") {
                        Integer.toHexString(((a[it * 2].toInt() and 0xFF) shl 8) or (a[it * 2 + 1].toInt() and 0xFF))
                    } + "/$prefix"
                } else r.skip(wire)
            }
        }
        return out
    }

    /** Rules of [code] as "full:x", "domain:x", "keyword:x" or "regexp:x". */
    fun domains(dat: ByteArray, code: String): List<String> {
        val out = ArrayList<String>()
        forEntry(dat, code) { r ->
            while (r.more()) {
                val (field, wire) = r.tag()
                if (field == 2 && wire == 2) {
                    val d = r.sub()
                    var type = 0
                    var value = ""
                    while (d.more()) {
                        val (f, w) = d.tag()
                        when {
                            f == 1 && w == 0 -> type = d.varint().toInt()
                            f == 2 && w == 2 -> value = d.bytes().decodeToString()
                            else -> d.skip(w)
                        }
                    }
                    if (value.isEmpty()) continue
                    out += when (type) {
                        0 -> "keyword:"
                        1 -> "regexp:"
                        2 -> "domain:"
                        else -> "full:"
                    } + value.lowercase()
                } else r.skip(wire)
            }
        }
        return out
    }

    /** The country codes in a .dat file. */
    fun codes(dat: ByteArray): List<String> {
        val out = ArrayList<String>()
        val top = Reader(dat, 0, dat.size)
        while (top.more()) {
            val (field, wire) = top.tag()
            if (field != 1 || wire != 2) { top.skip(wire); continue }
            val e = top.sub()
            while (e.more()) {
                val (f, w) = e.tag()
                if (f == 1 && w == 2) { out += e.bytes().decodeToString(); break } else e.skip(w)
            }
        }
        return out
    }

    /** Calls [body] with a reader positioned at the start of the entry whose country_code is [code]. */
    private fun forEntry(dat: ByteArray, code: String, body: (Reader) -> Unit) {
        val top = Reader(dat, 0, dat.size)
        while (top.more()) {
            val (field, wire) = top.tag()
            if (field != 1 || wire != 2) { top.skip(wire); continue }
            val e = top.sub()
            val start = e.pos
            var name: String? = null
            while (e.more()) {
                val (f, w) = e.tag()
                if (f == 1 && w == 2) { name = e.bytes().decodeToString(); break } else e.skip(w)
            }
            if (name.equals(code, ignoreCase = true)) {
                body(Reader(dat, start, e.end))
                return
            }
        }
        throw IOException("No \"$code\" list in this file")
    }

    private class Reader(val b: ByteArray, var pos: Int, val end: Int) {
        fun more() = pos < end
        fun varint(): Long {
            var shift = 0
            var result = 0L
            while (true) {
                if (pos >= end) throw IOException("Truncated .dat file")
                val x = b[pos++].toInt() and 0xFF
                result = result or ((x and 0x7F).toLong() shl shift)
                if (x and 0x80 == 0) return result
                shift += 7
                if (shift > 63) throw IOException("Bad .dat file")
            }
        }
        fun tag(): Pair<Int, Int> = varint().let { (it ushr 3).toInt() to (it and 7).toInt() }
        fun len(): Int {
            val n = varint().toInt()
            if (n < 0 || pos + n > end) throw IOException("Bad .dat file")
            return n
        }
        fun bytes(): ByteArray { val n = len(); return b.copyOfRange(pos, pos + n).also { pos += n } }
        fun sub(): Reader { val n = len(); return Reader(b, pos, pos + n).also { pos += n } }
        fun skip(wire: Int) {
            when (wire) {
                0 -> varint()
                1 -> pos += 8
                2 -> { val n = len(); pos += n } // not pos += len(): that reads pos before len() moves it
                5 -> pos += 4
                else -> throw IOException("Bad .dat file")
            }
        }
    }
}
