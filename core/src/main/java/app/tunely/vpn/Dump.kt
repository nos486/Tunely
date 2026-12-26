package app.tunely.vpn

import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.IdentityHashMap

/**
 * A pcap file, for Wireshark and the like, with what [app] sends and gets, or all apps that are recorded.
 *
 * Tunely carries streams and not packets, so the packets here are made again from what is in them. The
 * contents, their order and their times are real; the packets' sizes, numbers and the app's address are not.
 * Where only a site's name is known, it gets an address of [MADE_UP], and a DNS answer in the file says so.
 */
class Dump(val file: File, val app: String?, private val maxBytes: Long = MAX_BYTES) : Closeable {
    private class Flow(val local: Int, val remote: ByteArray) {
        /** The next numbers of the app's side and of the other one. */
        var up = 1_000
        var down = 5_000
    }

    val since = System.currentTimeMillis()
    @Volatile var packets = 0
        private set
    @Volatile var bytes = 0L
        private set
    /** Why it stopped by itself, or null. */
    @Volatile var stopped: String? = null
        private set

    private val out = BufferedOutputStream(file.outputStream(), 64 * 1024)
    private val flows = IdentityHashMap<Requests.Live, Flow>()
    private val made = HashMap<String, ByteArray>()
    private var nextPort = 10_000
    private var closed = false

    init {
        // Magic number, version 2.4, no time zone, the longest packet, and "raw IP" for what is in it.
        write(ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).putInt(0xA1B2C3D4.toInt()).putShort(2).putShort(4).putInt(0).putInt(0).putInt(65_535).putInt(101).array())
    }

    private fun wants(r: Requests.Live) = !closed && stopped == null && (app == null || r.app == app)

    @Synchronized
    fun data(r: Requests.Live, up: Boolean, buf: ByteArray, from: Int, n: Int) {
        if (!wants(r)) return
        guarded {
            val f = flowOf(r)
            if (!r.tcp) return@guarded packet(f, r, up, 0, buf, from, n)
            var i = from
            while (i < from + n) {
                val part = minOf(SEGMENT, from + n - i)
                packet(f, r, up, PSH or ACK, buf, i, part)
                if (up) f.up += part else f.down += part
                i += part
            }
        }
    }

    /** [r] is over. [refused]: it never got through, or was cut. */
    @Synchronized
    fun end(r: Requests.Live, refused: Boolean) {
        val f = flows[r]
        if (!wants(r) || f == null && !refused) return
        guarded {
            if (r.tcp) {
                val flow = f ?: flowOf(r, answered = false)
                if (refused) packet(flow, r, up = false, RST or ACK)
                else {
                    packet(flow, r, up = false, FIN or ACK)
                    flow.down++
                    packet(flow, r, up = true, FIN or ACK)
                }
            }
        }
        flows.remove(r)
    }

    private inline fun guarded(act: () -> Unit) {
        try {
            act()
            if (bytes >= maxBytes) stopped = "it is as big as it may get"
        } catch (e: IOException) {
            stopped = e.message ?: "it could not be written"
        }
    }

    private fun flowOf(r: Requests.Live, answered: Boolean = true): Flow = flows[r] ?: run {
        val f = Flow(nextPort, addressOf(r))
        nextPort = if (nextPort == 65_535) 10_000 else nextPort + 1
        flows[r] = f
        if (r.tcp) {
            packet(f, r, up = true, SYN)
            f.up++
            if (answered) {
                packet(f, r, up = false, SYN or ACK)
                f.down++
                packet(f, r, up = true, ACK)
            }
        }
        f
    }

    private fun addressOf(r: Requests.Live): ByteArray {
        val name = r.name
        val known = r.ip?.let { InetAddress.getByName(it).address }
        if (name == null) return known ?: byteArrayOf(0, 0, 0, 0)
        val key = name + " " + r.ip
        return made.getOrPut(key) {
            val n = made.size + 1
            val a = known ?: byteArrayOf(MADE_UP[0], (MADE_UP[1] + (n shr 16 and 1)).toByte(), (n shr 8).toByte(), n.toByte())
            // Wireshark reads names from these.
            val query = DnsWire.query(name, if (a.size == 4) DnsWire.TYPE_A else DnsWire.TYPE_AAAA, n and 0xFFFF)
            val answer = DnsWire.answer(query, listOf(a), 60)
            udp(PHONE, 53_000, DNS, 53, query, 0, query.size)
            udp(DNS, 53, PHONE, 53_000, answer, 0, answer.size)
            a
        }
    }

    private fun packet(f: Flow, r: Requests.Live, up: Boolean, flags: Int, buf: ByteArray = NOTHING, from: Int = 0, n: Int = 0) {
        val phone = if (f.remote.size == 4) PHONE else PHONE_V6
        val src = if (up) phone else f.remote
        val dst = if (up) f.remote else phone
        val sport = if (up) f.local else r.port
        val dport = if (up) r.port else f.local
        if (!r.tcp) return udp(src, sport, dst, dport, buf, from, n)
        val head = ByteBuffer.allocate(20).putShort(sport.toShort()).putShort(dport.toShort())
            .putInt(if (up) f.up else f.down).putInt(if (flags and ACK == 0) 0 else if (up) f.down else f.up)
            .put((5 shl 4).toByte()).put(flags.toByte()).putShort(WINDOW).putShort(0).putShort(0).array()
        ip(6, 16, src, dst, head, buf, from, n)
    }

    private fun udp(src: ByteArray, sport: Int, dst: ByteArray, dport: Int, buf: ByteArray, from: Int, n: Int) =
        ip(17, 6, src, dst, ByteBuffer.allocate(8).putShort(sport.toShort()).putShort(dport.toShort()).putShort((8 + n).toShort()).putShort(0).array(), buf, from, n)

    /** Writes one packet. [sumAt] is where its [head] has the checksum. */
    private fun ip(protocol: Int, sumAt: Int, src: ByteArray, dst: ByteArray, head: ByteArray, buf: ByteArray, from: Int, n: Int) {
        val length = head.size + n
        val v4 = src.size == 4
        val pseudo = ByteBuffer.allocate(src.size * 2 + 8).put(src).put(dst).putInt(length).putInt(protocol).array()
        val sum = checksum(pseudo, 0, pseudo.size, checksum(head, 0, head.size, checksum(buf, from, n))).inv() and 0xFFFF
        ByteBuffer.wrap(head).putShort(sumAt, (if (sum == 0) 0xFFFF else sum).toShort())
        val ip = if (v4) {
            ByteBuffer.allocate(20).put(0x45).put(0).putShort((20 + length).toShort()).putShort(packets.toShort()).putShort(0x4000).put(64).put(protocol.toByte())
                .putShort(0).put(src).put(dst).also { it.putShort(10, checksum(it.array(), 0, 20).inv().toShort()) }.array()
        } else ByteBuffer.allocate(40).putInt(0x60000000).putShort(length.toShort()).put(protocol.toByte()).put(64).put(src).put(dst).array()
        val now = System.currentTimeMillis()
        val size = ip.size + length
        write(ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putInt((now / 1000).toInt()).putInt((now % 1000 * 1000).toInt()).putInt(size).putInt(size).array())
        write(ip)
        write(head)
        write(buf, from, n)
        packets++
    }

    /** The sum of 16-bit words, folded, with what was summed [before]. Only the last part may have an odd length, so it comes first. */
    private fun checksum(b: ByteArray, from: Int, n: Int, before: Int = 0): Int {
        var s = before.toLong()
        var i = from
        val end = from + n
        while (i + 1 < end) {
            s += ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < end) s += (b[i].toInt() and 0xFF) shl 8
        while (s shr 16 != 0L) s = (s and 0xFFFF) + (s shr 16)
        return s.toInt()
    }

    private fun write(b: ByteArray, from: Int = 0, n: Int = b.size) {
        out.write(b, from, n)
        bytes += n
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        flows.clear()
        try {
            out.close()
        } catch (e: IOException) {
            stopped = e.message ?: "it could not be written"
        }
    }

    companion object {
        const val MAX_BYTES = 200L * 1024 * 1024
        private const val SEGMENT = 1_400
        private const val WINDOW: Short = 0x7FFF
        private const val FIN = 1
        private const val SYN = 2
        private const val RST = 4
        private const val PSH = 8
        private const val ACK = 16
        private val NOTHING = ByteArray(0)
        private val PHONE = byteArrayOf(10, 111, 0, 1)
        private val DNS = byteArrayOf(10, 111, 0, 53)
        private val PHONE_V6: ByteArray = InetAddress.getByName("fd00:111::1").address
        /** 198.18.0.0/15, which nobody has on the internet. */
        private val MADE_UP = byteArrayOf(198.toByte(), 18)
    }
}
