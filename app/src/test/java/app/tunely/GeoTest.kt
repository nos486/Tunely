package app.tunely

import app.tunely.geo.GeoDat
import app.tunely.geo.IranRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

class GeoTest {
    @Test
    fun rangesMergeAndMatch() {
        val r = IranRules.buildRanges(listOf("10.0.0.0/24", "10.0.1.0/24", "2.176.0.0/12", "fe80::/10", "bad"))
        assertEquals(2, r.size / 2) // 10.0.0.0/24 and 10.0.1.0/24 merged; IPv6 and junk skipped
        fun ip(s: String) = IranRules.parseIpv4(s)!!.toLong() and 0xFFFFFFFFL
        assertTrue(IranRules.inRanges(r, ip("10.0.1.255")))
        assertTrue(IranRules.inRanges(r, ip("2.191.255.255")))
        assertFalse(IranRules.inRanges(r, ip("10.0.2.0")))
        assertFalse(IranRules.inRanges(r, ip("8.8.8.8")))
    }

    @Test
    fun readsOneCountryFromDatFiles() {
        fun varint(o: ByteArrayOutputStream, v: Int) { var x = v; while (x >= 0x80) { o.write((x and 0x7F) or 0x80); x = x ushr 7 }; o.write(x) }
        fun field(o: ByteArrayOutputStream, f: Int, b: ByteArray) { varint(o, (f shl 3) or 2); varint(o, b.size); o.write(b) }
        fun entry(code: String, items: List<ByteArray>): ByteArray = ByteArrayOutputStream().also { e ->
            field(e, 1, code.toByteArray()); items.forEach { field(e, 2, it) }
        }.toByteArray()
        fun cidr(ip: ByteArray, prefix: Int) = ByteArrayOutputStream().also { field(it, 1, ip); varint(it, 2 shl 3); varint(it, prefix) }.toByteArray()
        fun domain(type: Int, v: String) = ByteArrayOutputStream().also { varint(it, 1 shl 3); varint(it, type); field(it, 2, v.toByteArray()) }.toByteArray()

        val ip = ByteArrayOutputStream().also {
            field(it, 1, entry("US", listOf(cidr(byteArrayOf(8, 8, 8, 0), 24))))
            field(it, 1, entry("IR", listOf(cidr(byteArrayOf(2, 176.toByte(), 0, 0), 12))))
        }.toByteArray()
        assertEquals(listOf("2.176.0.0/12"), GeoDat.cidrs(ip, "ir"))
        assertEquals(listOf("US", "IR"), GeoDat.codes(ip))

        val site = ByteArrayOutputStream().also {
            field(it, 1, entry("IR", listOf(domain(2, "Digikala.com"), domain(3, "a.b.ir"), domain(0, "shaparak"))))
        }.toByteArray()
        assertEquals(listOf("domain:digikala.com", "full:a.b.ir", "keyword:shaparak"), GeoDat.domains(site, "IR"))
    }

    @Test
    fun bundledListsCoverIran() {
        val dir = listOf(File("src/main/assets/geo"), File("app/src/main/assets/geo")).first { it.isDirectory }
        val r = IranRules.buildRanges(File(dir, "ir-ip.txt").readLines())
        fun ip(s: String) = IranRules.parseIpv4(s)!!.toLong() and 0xFFFFFFFFL
        assertTrue(r.size / 2 > 100)
        assertTrue(IranRules.inRanges(r, ip("2.176.0.1")))
        assertFalse(IranRules.inRanges(r, ip("8.8.8.8")))
        val sites = File(dir, "ir-site.txt").readLines().toSet()
        // The whole .ir TLD, and Iranian names outside it.
        assertTrue(sites.containsAll(listOf("domain:ir", "domain:digikala.com", "domain:varzesh3.com")))
        assertFalse("domain:google.com" in sites)
    }
}
