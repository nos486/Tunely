package app.tunely

import app.tunely.data.LogBus
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/** Work that waits most of its time, such as one side of a connection. A VPN has thousands of these. */
object Background {
    /**
     * Runs a block beside the rest, under a name. A thread of the system each, unless the host has
     * something lighter: macOS gives a program only a few thousand of those.
     */
    @Volatile var start: (name: String, block: () -> Unit) -> Unit = ::systemThread

    fun systemThread(name: String, block: () -> Unit) {
        thread(isDaemon = true, name = name) { block() }
    }

    /**
     * Gives every connection to [server] to [handle], until it is closed. Running out of threads or
     * files costs the connections of that moment, and never ends the server: all traffic depends on it.
     */
    fun serve(
        server: ServerSocket,
        name: String,
        run: (name: String, block: () -> Unit) -> Unit = { n, b -> start(n, b) },
        handle: (Socket) -> Unit,
    ) = thread(name = name, isDaemon = true) {
        var told = 0L
        while (!server.isClosed) {
            var client: Socket? = null
            try {
                client = server.accept()
                val c = client
                run("$name-conn") { handle(c) }
            } catch (e: Throwable) {
                runCatching { client?.close() }
                if (server.isClosed) break
                val now = System.currentTimeMillis()
                if (now - told > 60_000) {
                    told = now
                    LogBus.w(null, "Too much at once: some connections were refused (${e.message ?: e.javaClass.simpleName})")
                }
                // Until some of the others have ended.
                runCatching { Thread.sleep(50) }
            }
        }
    }
}
