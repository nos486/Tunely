package app.tunely.mac

import app.tunely.Host
import app.tunely.data.Kind
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.tunnel.PacketClient
import app.tunely.tunnel.PacketLink
import app.tunely.tunnel.PacketPipe
import app.tunely.tunnel.TunnelAddress
import app.tunely.vpn.Socks5Client
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.file.Files
import kotlin.concurrent.thread
import kotlin.random.Random

/** The proxy in front of the VPN protocols, with a made-up network behind it. */
class NetstackTest {
    @Before fun start() {
        assumeTrue("jni/netstack is not built", File(System.getProperty("tunely.netstack").orEmpty()).isFile)
        val dir = Files.createTempDirectory("tunely").toFile()
        Host.current = MacHost(dir, File(dir, "xray"), { ByteArray(32) }, SystemProxy(File(dir, "p.json")) { Finished(0, "") })
        Store.init()
    }

    private fun link(network: Network, port: Int = ServerSocket(0).use { it.localPort }) =
        PacketLink(Profile(kind = Kind.WIREGUARD, name = "Test"), port) { network }.also { it.connect() } to port

    @Test fun carriesConnectionsBothWays() {
        val network = Network()
        val (link, port) = link(network)
        val sent = Random(1).nextBytes(400_000)
        val got = arrayOfNulls<ByteArray>(3)
        // Several at a time, by address and by name.
        List(got.size) { i ->
            thread {
                Socks5Client.connect(port, if (i == 0) "10.9.0.7" else "echo.test", 7, 10_000).use { s ->
                    s.soTimeout = 30_000
                    s.getOutputStream().write(sent)
                    // The network answers only after this.
                    s.shutdownOutput()
                    got[i] = s.getInputStream().readBytes()
                }
            }
        }.forEach { it.join(40_000) }
        got.forEach { assertArrayEquals(sent, it) }
        assertTrue(link.sent >= sent.size * 3 && link.received >= sent.size * 3)
        try {
            Socks5Client.connect(port, "10.9.0.7", 8, 10_000).close()
            fail("Nothing listens there")
        } catch (_: IOException) {
        }
        // A program that is gone, in the middle of it all.
        Socks5Client.connect(port, "10.9.0.7", 7, 10_000).use {
            it.setSoLinger(true, 0)
            it.getOutputStream().write(1)
        }
        for (i in 0..100) if (network.resets == 0) Thread.sleep(50)
        assertEquals(1, network.resets)
        link.close()
        assertFalse(link.isAlive())
        assertTrue(network.closed)
        // The port is free again, and a second start works.
        val (again, _) = link(Network(), port)
        Socks5Client.connect(port, "echo.test", 7, 10_000).use {
            it.getOutputStream().write("hello".toByteArray())
            it.shutdownOutput()
            it.soTimeout = 10_000
            assertEquals("hello", it.getInputStream().readBytes().decodeToString())
        }
        again.close()
    }

    /** The netstack sleeps while nothing happens. What gets lost right after that still has to be sent again. */
    @Test fun wakesFromSilence() {
        val network = Network()
        val (link, port) = link(network)
        Socks5Client.connect(port, "10.9.0.7", 7, 10_000).use { s ->
            s.soTimeout = 15_000
            s.getOutputStream().write("hel".toByteArray())
            Thread.sleep(3_000)
            network.lose = 1
            val before = System.nanoTime()
            s.getOutputStream().write("lo".toByteArray())
            s.shutdownOutput()
            assertEquals("hello", s.getInputStream().readBytes().decodeToString())
            assertEquals(0, network.lose)
            assertTrue((System.nanoTime() - before) / 1_000_000 < 8_000)
        }
        link.close()
    }

    /** 10.9.0.7 gives back on port 7 what it got, once that has ended. Its DNS finds it under any name. */
    private class Network : PacketClient {
        @Volatile var closed = false
        @Volatile var resets = 0
        /** So many of the packets with data that come next don't arrive. */
        @Volatile var lose = 0
        private lateinit var pipe: PacketPipe
        private var reader: Thread? = null

        private class Conn(var next: Int) {
            var mine = 1000
            val data = ByteArrayOutputStream()
            var ended = false
            var acked = 1000
            var given = 0
            var sentAt = 0L
        }

        override fun connect() = TunnelAddress("10.9.0.2", listOf("10.9.0.1"), 1300)
        override fun isAlive() = !closed
        override fun close() {
            closed = true
            reader?.join(5_000)
        }

        override fun start(pipe: PacketPipe) {
            this.pipe = pipe
            reader = thread {
                val conns = HashMap<Int, Conn>()
                val buf = ByteArray(2048)
                while (!closed) {
                    val n = pipe.read(buf, 0, 5)
                    if (n < 0) break
                    if (n > 0) take(ByteBuffer.wrap(buf.copyOf(n)), conns)
                    // One segment at a time, and again if it got lost.
                    for ((port, c) in conns) if (c.ended && System.nanoTime() - c.sentAt > 200_000_000) give(port, c)
                }
            }
        }

        private fun take(p: ByteBuffer, conns: HashMap<Int, Conn>) {
            val head = (p.get(0).toInt() and 15) * 4
            val from = p.getShort(head).toInt() and 0xFFFF
            val to = p.getShort(head + 2).toInt()
            if (p.get(9).toInt() == 17) return answer(p, head, from)
            val seq = p.getInt(head + 4)
            val ack = p.getInt(head + 8)
            val flags = p.get(head + 13).toInt()
            val body = head + (p.get(head + 12).toInt() shr 4 and 15) * 4
            if (flags and RST != 0) {
                if (conns.remove(from) != null) resets++
                return
            }
            if (flags and SYN != 0) {
                if (to != 7) return tcp(to, from, 0, seq + 1, RST or ACK)
                val c = conns.getOrPut(from) { Conn(seq + 1) }
                tcp(7, from, c.mine, c.next, SYN or ACK)
                return
            }
            val c = conns[from] ?: return
            val size = p.limit() - body
            if (size > 0 && lose > 0) {
                lose--
                return
            }
            if (seq == c.next && !c.ended) {
                c.data.write(p.array(), body, size)
                c.next += size
                if (flags and FIN != 0) {
                    c.next++
                    c.ended = true
                }
            }
            if (size > 0 || flags and FIN != 0) tcp(7, from, c.mine + 1 + c.given, c.next, ACK)
            if (c.ended) {
                val done = ack - c.mine - 1
                if (done > c.data.size()) conns.remove(from)
                else if (done > c.given || c.sentAt == 0L) {
                    c.given = done
                    give(from, c)
                }
            }
        }

        private fun give(port: Int, c: Conn) {
            c.sentAt = System.nanoTime()
            val all = c.data.toByteArray()
            val part = all.copyOfRange(c.given, minOf(c.given + 1200, all.size))
            tcp(7, port, c.mine + 1 + c.given, c.next, if (c.given + part.size == all.size) ACK or FIN else ACK, part)
        }

        private fun answer(p: ByteBuffer, head: Int, from: Int) {
            val q = p.array().copyOfRange(head + 8, p.limit())
            q[2] = 0x81.toByte()
            q[3] = 0x80.toByte()
            q[7] = 1
            send(17, 1, udp(from, q + byteArrayOf(0xC0.toByte(), 12, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4, 10, 9, 0, 7)))
        }

        private fun udp(to: Int, data: ByteArray): ByteBuffer =
            ByteBuffer.allocate(8 + data.size).putShort(53).putShort(to.toShort()).putShort((8 + data.size).toShort()).putShort(0).put(data)

        private fun tcp(from: Int, to: Int, seq: Int, ack: Int, flags: Int, data: ByteArray = ByteArray(0)) = send(
            6, 7,
            ByteBuffer.allocate(20 + data.size).putShort(from.toShort()).putShort(to.toShort()).putInt(seq).putInt(ack)
                .put(0x50).put(flags.toByte()).putShort(-1).putInt(0).put(data),
        )

        private fun send(protocol: Int, host: Int, body: ByteBuffer) {
            val size = body.capacity()
            val p = ByteBuffer.allocate(20 + size)
            p.put(0x45).put(0).putShort((20 + size).toShort()).putInt(0).put(64).put(protocol.toByte()).putShort(0)
            p.put(byteArrayOf(10, 9, 0, host.toByte(), 10, 9, 0, 2)).put(body.array())
            p.putShort(10, sum(p.array(), 0, 20, 0))
            // With the addresses, the protocol and the length, as TCP and UDP want it.
            p.putShort(20 + if (protocol == 6) 16 else 6, sum(p.array(), 12, 8 + size, protocol + size))
            pipe.write(p.array(), 0, p.capacity())
        }

        private fun sum(b: ByteArray, at: Int, size: Int, start: Int): Short {
            var s = start
            for (i in 0 until size) s += (b[at + i].toInt() and 0xFF) shl if (i % 2 == 0) 8 else 0
            while (s shr 16 != 0) s = (s and 0xFFFF) + (s shr 16)
            return s.inv().toShort()
        }
    }

    private companion object {
        const val FIN = 1
        const val SYN = 2
        const val RST = 4
        const val ACK = 16
    }
}
