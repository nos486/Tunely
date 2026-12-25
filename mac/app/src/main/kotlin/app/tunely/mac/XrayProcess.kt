package app.tunely.mac

import app.tunely.XrayCore
import app.tunely.vpn.Socks5Client
import app.tunely.xray.XrayConfigException
import app.tunely.xray.freePort
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File
import java.io.IOException
import java.net.Socket
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.concurrent.thread

/**
 * Xray's own program, one process for each connection. It reads its config, which has the
 * connection's secrets, from its input: nothing is written to the disk.
 */
class XrayProcess(private val program: File, private val onMessage: (String) -> Unit) : XrayCore {
    override val version: String by lazy {
        runCatching { run(program.path, "version").output.lineSequence().first().split(' ')[1] }.getOrDefault("?")
    }

    @Volatile private var process: Process? = null
    @Volatile private var stopped = false
    private var socksPort = 0
    private var apiPort = 0
    private var countedAt = 0L

    override val running: Boolean get() = process?.isAlive == true

    override fun start(config: String) {
        val root = Json.parseToJsonElement(config).jsonObject
        socksPort = root.getValue("inbounds").jsonArray[0].jsonObject.getValue("port").jsonPrimitive.content.toInt()
        apiPort = freePort()
        val p = try {
            ProcessBuilder(program.path, "run", "-c", "stdin:").redirectErrorStream(true).start()
        } catch (e: IOException) {
            throw XrayConfigException("Xray could not start on this Mac: ${e.message}")
        }
        process = p
        live += p
        p.onExit().thenRun { live -= p }
        val said = ArrayDeque<String>()
        thread(isDaemon = true, name = "xray-output") {
            runCatching {
                p.inputStream.bufferedReader().forEachLine { line ->
                    synchronized(said) {
                        said += line
                        if (said.size > 20) said.removeFirst()
                    }
                    // Whatever comes of it: once nobody reads on, Xray stands still at its next line.
                    if (WORTH_TELLING.any { it in line }) runCatching { onMessage(line.substringAfter("] ").take(300)) }
                }
            }
        }
        runCatching { p.outputStream.use { it.write(withCounters(root).toString().toByteArray()) } }

        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(START_SEC)
        try {
            while (true) {
                if (stopped) throw IOException("Cancelled")
                if (!p.isAlive) {
                    Thread.sleep(100) // for its last words
                    val why = synchronized(said) { said.lastOrNull { it.isNotBlank() }.orEmpty() }
                    if ("address already in use" in why) throw IOException("Port $socksPort on this Mac is in use")
                    throw XrayConfigException("Xray rejected this config: ${why.takeLast(300)}")
                }
                if (runCatching { Socket(Socks5Client.LOCALHOST, socksPort).close() }.isSuccess) return
                if (System.nanoTime() > end) throw IOException("Xray did not start in $START_SEC s")
                Thread.sleep(50)
            }
        } catch (e: Exception) {
            stop()
            throw e
        }
    }

    /** Adds a way to read the byte counters, and nothing else, on a port of 127.0.0.1. What it logs stays in here, see [WORTH_TELLING]. */
    private fun withCounters(root: JsonObject): JsonObject = JsonObject(
        root + ("api" to buildJsonObject {
            put("tag", "api")
            put("listen", "127.0.0.1:$apiPort")
            putJsonArray("services") { add("StatsService") }
        }) + ("log" to buildJsonObject { put("loglevel", "info") }),
    )

    override fun measure(url: String): Long {
        val u = URI(url)
        val start = System.nanoTime()
        Socks5Client.connect(socksPort, u.host, 443, PROBE_MS).use { plain ->
            val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(plain, u.host, 443, true) as SSLSocket
            tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
            tls.outputStream.write("GET ${u.rawPath} HTTP/1.1\r\nHost: ${u.host}\r\nConnection: close\r\n\r\n".toByteArray())
            val status = tls.inputStream.bufferedReader().readLine() ?: throw IOException("no answer from ${u.host}")
            if (status.split(' ').getOrNull(1)?.firstOrNull() != '2') throw IOException("${u.host} answered $status")
        }
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
    }

    override fun traffic(): Pair<Long, Long> {
        val now = System.nanoTime()
        // Asking runs a program, so not at every look.
        if (!running || now - countedAt < TimeUnit.SECONDS.toNanos(COUNT_EVERY_SEC)) return 0L to 0L
        countedAt = now
        val answer = runCatching {
            run(program.path, "api", "statsquery", "--server=127.0.0.1:$apiPort", "-pattern", "outbound>>>proxy>>>", "-reset", "-timeout", "2")
        }.getOrNull() ?: return 0L to 0L
        return if (answer.code == 0) counters(answer.output) else 0L to 0L
    }

    override fun stop() {
        stopped = true
        val p = process ?: return
        p.destroy()
        if (!p.waitFor(2, TimeUnit.SECONDS)) p.destroyForcibly()
    }

    companion object {
        private const val START_SEC = 10L
        private const val PROBE_MS = 15_000
        private const val COUNT_EVERY_SEC = 3L

        /** Xray must not outlive Tunely, however that ends. */
        private val live: MutableSet<Process> = ConcurrentHashMap.newKeySet<Process>().also { all ->
            Runtime.getRuntime().addShutdownHook(Thread { all.forEach { it.destroy() } })
        }

        /** A new connection to the server failed. Xray says so to those who ask for all it does. */
        private const val NOT_REACHED = "failed to find an available destination"
        private val WORTH_TELLING = listOf("[Warning]", "[Error]", NOT_REACHED)

        /** Reads {"stat":[{"name":"outbound>>>proxy>>>traffic>>>uplink","value":"12"}, …]}. A counter at zero has no value. */
        fun counters(json: String): Pair<Long, Long> {
            val stats = runCatching { Json.parseToJsonElement(json).jsonObject["stat"]?.jsonArray }.getOrNull() ?: return 0L to 0L
            fun of(direction: String) = stats.map { it.jsonObject }.filter { it["name"]?.jsonPrimitive?.content?.endsWith(direction) == true }
                .sumOf { (it["value"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L }
            return of(">>>uplink") to of(">>>downlink")
        }

        /** Ends the ones that a crash of Tunely left behind. Their ports would still be taken. */
        fun stopLeftovers(program: File) {
            ProcessHandle.allProcesses().filter { it.info().command().orElse("") == program.path }.forEach { it.destroy() }
        }
    }
}
