package app.tunely.mac

import app.tunely.data.KeyhanLogin
import app.tunely.data.KeyhanServer
import app.tunely.data.LogBus
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.keyhan.KeyhanException
import app.tunely.service.ForwardStatus
import app.tunely.service.Link
import app.tunely.vpn.VpnUpstream
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random

/** What Keyhan needs from the program around it. */
interface KeyhanHelp {
    /** The IPv4 address of [name], asked beside the VPN; null if there is none. */
    fun lookup(name: String): String?

    /** These servers are reached beside the VPN from now on. */
    fun reachBeside(servers: List<String>)

    /** Asks the user, and waits; [choices] are the only answers if there are any. Null if cancelled. */
    fun ask(profile: Profile, title: String, hint: String, choices: List<String> = emptyList()): String?

    /** Shows something the user has to know to sign in. */
    fun tell(profile: Profile, title: String, text: String, copy: String = "")

    /** Signed in or given up: takes the questions off the screen. */
    fun enough(profile: Profile)
}

/**
 * A Keyhan connection. Its library exists for Android only, so it runs inside a very small Linux
 * (mac/keyhan), started by [program]. This side sends it the licence, and what the user answers. The
 * lines between the two are listed in mac/keyhan/guest/agent.c.
 */
class KeyhanLink(
    private val program: List<String>,
    private val console: File,
    private val profile: Profile,
    private val socksPort: Int,
    private val help: KeyhanHelp,
    private val onDns: (List<String>) -> Unit = {},
) : Link {
    private sealed interface Event {
        data object Ready : Event
        data object Up : Event
        data class Failed(val again: Boolean, val text: String) : Event
    }

    private val login: KeyhanLogin = profile.keyhan ?: KeyhanLogin()
    private val events = LinkedBlockingQueue<Event>()
    private var process: Process? = null
    private var holdsSlot = false
    @Volatile private var closed = false
    @Volatile private var up = false
    @Volatile override var endReason: String? = null
        private set
    @Volatile override var sent = 0L
        private set
    @Volatile override var received = 0L
        private set

    // What the server said, kept for the next connection.
    private var newAddress: String? = null
    private val newServers = mutableListOf<KeyhanServer>()
    private var newRandom: Boolean? = null

    override fun connect() {
        if (login.params.isEmpty()) throw KeyhanException("Choose your Keyhan licence file")
        if (login.servers.isEmpty()) throw KeyhanException("The licence file names no server")
        if (!slot.tryAcquire(20, TimeUnit.SECONDS)) throw IOException("The previous Keyhan connection is still closing")
        synchronized(this) {
            holdsSlot = true
            if (closed) {
                letGo()
                throw IOException("Closed")
            }
        }
        val names = if (login.random) login.servers.shuffled() else login.servers
        val servers = names.mapNotNull { s -> help.lookup(s.address)?.let { s to it } }
        if (servers.isEmpty()) throw IOException("Could not find the address of the Keyhan server")
        help.reachBeside(servers.map { it.second })

        start()
        if (next(START_SEC) != Event.Ready) throw IOException("Keyhan's small Linux did not start")
        setUp(servers).forEach(::send)
        next(SIGN_IN_SEC)?.takeIf { it == Event.Up } ?: throw IOException("No answer from the Keyhan server")
        help.enough(profile)
        remember()
        onDns(login.dnsServers)
        up = true
    }

    private fun start() = synchronized(this) {
        if (closed) throw IOException("Closed")
        val p = ProcessBuilder(program + listOf("--bridge", "$socksPort", card(login.machineId), console.path))
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        process = p
        thread(isDaemon = true, name = "keyhan-lines") {
            runCatching { p.inputStream.bufferedReader().forEachLine(::heard) }
            events.offer(Event.Failed(true, "Keyhan's small Linux stopped"))
        }
    }

    private fun setUp(servers: List<Pair<KeyhanServer, String>>): List<String> = buildList {
        add("time ${System.currentTimeMillis() / 1000}")
        add("module ${login.module} ${login.params}")
        add("password ${encode(profile.password)}")
        add("user ${login.userId}")
        add("client ${login.clientPort} ${login.machineId}")
        add("address ${login.localIp.ifBlank { "10.2.0.${Random.nextInt(1, 255)}" }}")
        add("version ${login.versionParts().joinToString(" ")}")
        add("info ${encode("Apple")} ${encode("Mac")} ${encode(System.getProperty("os.version").orEmpty().substringBefore('.'))}")
        login.dnsServers.forEach { add("dns $it") }
        servers.forEach { (s, ip) -> add("server $ip ${s.id} ${encode(s.name)}") }
        add("connect")
    }

    /** The next thing that decides something. Null when nothing comes; throws what went wrong. */
    private fun next(sec: Long): Event? {
        val e = events.poll(sec, TimeUnit.SECONDS)
        if (closed) throw IOException("Closed")
        if (e is Event.Failed) throw if (e.again) IOException(e.text) else KeyhanException(e.text)
        return e
    }

    private fun send(line: String) = synchronized(this) {
        val out = process?.outputStream ?: return@synchronized
        runCatching {
            out.write("$line\n".toByteArray())
            out.flush()
        }
    }

    private fun heard(line: String) {
        val f = line.split(' ')
        fun text(i: Int) = decode(f.getOrElse(i) { "-" })
        when (f[0]) {
            "ready" -> events.offer(Event.Ready)
            "up" -> events.offer(Event.Up)
            "failed" -> events.offer(Event.Failed(f.getOrNull(1) == "1", text(2).ifBlank { "Keyhan stopped" }))
            "log" -> text(1).trim().take(300).takeIf { it.isNotEmpty() }?.let { LogBus.i(profile, "Keyhan: $it") }
            "traffic" -> {
                sent = f.getOrNull(1)?.toLongOrNull() ?: sent
                received = f.getOrNull(2)?.toLongOrNull() ?: received
            }
            "address" -> newAddress = f.getOrNull(1)
            "server" -> newServers += KeyhanServer(f.getOrElse(1) { return }, f.getOrNull(2)?.toLongOrNull() ?: return, text(3))
            "random" -> newRandom = f.getOrNull(1) == "1"
            "want-text" -> answer { help.ask(profile, text(1).ifBlank { "Keyhan" }, text(2))?.let { "text ${encode(it)}" } }
            "want-code" -> answer {
                val phone = text(1)
                help.ask(profile, "Keyhan code", if (phone.isBlank()) "Enter the code" else "Enter the code sent to $phone")?.let { "code ${encode(it)}" }
            }
            "want-method" -> answer {
                val offered = METHODS.filter { (bit, _) -> (f.getOrNull(1)?.toIntOrNull() ?: 0) and bit != 0 }
                val chosen = help.ask(profile, "Sign in to Keyhan with", "", offered.map { it.second })
                offered.firstOrNull { it.second == chosen }?.let { "method ${it.first}" }
            }
            "push" -> help.tell(profile, "Approve the sign-in", "Keyhan sent a request to your authenticator app. Approve it there.")
            "register" -> help.tell(profile, "Register this Mac", "Add this code to your authenticator app, then enter the code it shows.", copy = text(1))
        }
    }

    /** Asks on a thread of its own, so the lines after the question are still heard. */
    private fun answer(ask: () -> String?) {
        thread(isDaemon = true, name = "keyhan-question") {
            val line = runCatching(ask).getOrNull() ?: "cancel"
            if (!closed) send(line)
        }
    }

    private fun remember() = runCatching {
        Store.updateKeyhan(profile.id, login.params) { l ->
            l.copy(
                localIp = newAddress?.takeIf { it.isNotBlank() } ?: l.localIp,
                servers = newServers.toList().ifEmpty { l.servers },
                random = if (newServers.isEmpty()) l.random else newRandom == true,
            )
        }
    }

    override fun startForwards(): Map<String, ForwardStatus> = emptyMap()
    override fun retryFailed(current: Map<String, ForwardStatus>) = current

    override fun isAlive(): Boolean {
        if (closed || !up) return false
        val e = events.poll() as? Event.Failed ?: return true
        LogBus.w(profile, e.text)
        if (!e.again) endReason = e.text
        return false
    }

    override fun vpnUpstream(): VpnUpstream = VpnUpstream.Socks(socksPort)

    /** Signs out and switches the small Linux off. Blocks for up to a few seconds. */
    override fun close() {
        if (closed) return
        closed = true
        up = false
        events.offer(Event.Failed(true, "Closed"))
        help.enough(profile)
        val p = synchronized(this) { process }
        if (p != null) {
            // It signs out when its input ends.
            runCatching { p.outputStream.close() }
            val ended = runCatching { p.waitFor(STOP_SEC, TimeUnit.SECONDS) }.getOrDefault(false)
            if (!ended) p.destroyForcibly()
        }
        synchronized(this) { letGo() }
    }

    private fun letGo() {
        if (holdsSlot) slot.release()
        holdsSlot = false
    }

    companion object {
        /** The server knows this Mac as one device, so one connection at a time. */
        private val slot = Semaphore(1)

        private const val START_SEC = 40L
        /** The small Linux gives up before this, also when the user takes long to answer. */
        private const val SIGN_IN_SEC = 1_200L
        private const val STOP_SEC = 12L

        private val METHODS = listOf(4 to "One-time code", 8 to "Approve in the authenticator app", 2 to "Password")

        fun encode(s: String): String = if (s.isEmpty()) "-" else Base64.getEncoder().encodeToString(s.toByteArray())
        private fun decode(s: String): String = if (s == "-") "" else runCatching { Base64.getDecoder().decode(s).decodeToString() }.getOrDefault("")

        /** An address for the small Linux's network card: the same for a licence each time, so the Mac gives it the same IP. */
        fun card(machine: Long): String = "02:" + (0 until 5).joinToString(":") { "%02x".format((machine shr (8 * it)).toInt() and 0xFF) }
    }
}
