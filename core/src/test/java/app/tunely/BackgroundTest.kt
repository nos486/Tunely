package app.tunely

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger

class BackgroundTest {
    @Test
    fun aServerOutlivesASystemWithoutThreads() {
        val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val left = AtomicInteger(3)
        val loop = Background.serve(server, "test", { name, block ->
            if (left.getAndDecrement() > 0) throw OutOfMemoryError("unable to create native thread")
            Background.systemThread(name, block)
        }) { c -> c.use { it.getOutputStream().write(7) } }

        fun ask() = Socket(server.inetAddress, server.localPort).use { s ->
            s.soTimeout = 5_000
            runCatching { s.getInputStream().read() }.getOrDefault(-1)
        }
        repeat(3) { assertEquals(-1, ask()) }
        assertEquals(7, ask())
        assertTrue(loop.isAlive)
        server.close()
        loop.join(5_000)
        assertFalse(loop.isAlive)
    }
}
