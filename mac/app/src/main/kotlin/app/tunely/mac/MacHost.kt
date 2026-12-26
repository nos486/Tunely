package app.tunely.mac

import app.tunely.Background
import app.tunely.Host
import app.tunely.XrayCore
import app.tunely.data.AppRoutes
import app.tunely.data.DnsRoute
import app.tunely.data.DnsSettings
import app.tunely.data.LogBus
import app.tunely.data.Net
import app.tunely.data.Profile
import app.tunely.data.SiteRules
import app.tunely.data.Store
import app.tunely.geo.GeoRules
import app.tunely.keyhan.KeyhanException
import app.tunely.service.Link
import app.tunely.tunnel.VpnConfigException
import app.tunely.vpn.DnsFront
import app.tunely.vpn.DnsResolver
import app.tunely.vpn.DnsWire
import app.tunely.vpn.Socks5Client
import app.tunely.vpn.VpnConfig
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.Optional
import java.util.Properties
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Something a server wants to know while signing in. [answer] takes null when the user cancels. With
 * [choices], one of those. With [told], there is nothing to answer, only to read, and maybe to [copy].
 */
class Question(
    val profile: Profile,
    val title: String,
    val hint: String,
    val choices: List<String> = emptyList(),
    val told: Boolean = false,
    val copy: String = "",
    val answer: (String?) -> Unit,
)

class Alert(val title: String, val text: String)

/** Who the Mac's traffic goes through, and why it doesn't for a connection that should have it. */
data class SystemRoute(val ownerId: String? = null, val problems: Map<String, String> = emptyMap())

/**
 * What the shared part of Tunely (core) gets from macOS. A connection started "for this Mac" gets its
 * traffic from [Vpn], or, if the user prefers that, from the system's proxy settings ([wholeMac]).
 */
class MacHost(
    override val files: File,
    private val xrayProgram: File,
    key: () -> ByteArray = KeychainKey(File(files, "vault.bin")).let { k -> { k.bytes } },
    private val systemProxy: SystemProxy = SystemProxy(File(files, "proxy-before.json")),
    private val vpn: Vpn = Vpn(files, xrayProgram),
    private val outside: Outside = Outside(xrayProgram),
    // The tunnel's Xray is a copy in /var/run (vpn.sh).
    private val meter: AppMeter = AppMeter(listOfNotNull(Updates.runningApp()?.path?.plus("/"), xrayProgram.parent, "/var/run/tunely.", "/private/var/run/tunely.")),
) : Host, KeyhanHelp {
    private val box = SecretBox(key)
    private val settings = File(files, "settings.properties")

    private val _questions = MutableStateFlow<List<Question>>(emptyList())
    val questions: StateFlow<List<Question>> = _questions

    val alerts = MutableSharedFlow<Alert>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private val _route = MutableStateFlow(SystemRoute())
    val route: StateFlow<SystemRoute> = _route

    /** Stands before the connection's own proxy: follows the rules for sites, and keeps the local network out. */
    private var front: DnsFront? = null
    private var routedTo = 0

    private val _wholeMac = MutableStateFlow(true)

    /** Whether "this Mac" means every program, with a password, or only the apps that follow the proxy settings. */
    val wholeMac: StateFlow<Boolean> = _wholeMac

    init {
        files.mkdirs()
        // Each connection of each program takes a few, and macOS stops a program at a few thousand real threads.
        Background.start = { name, block -> Thread.ofVirtual().name(name).start(block) }
        if (!xrayProgram.canExecute()) xrayProgram.setExecutable(true)
        _wholeMac.value = setting(WHOLE_MAC, 1) == 1
    }

    /** Only while nothing runs: connections that are up would lose their way out. */
    fun setWholeMac(on: Boolean) {
        setSetting(WHOLE_MAC, if (on) 1 else 0)
        _wholeMac.value = on
    }

    /** Connections run, or are about to. With the VPN, they need a way out beside it from their start. */
    fun openWayOut() {
        if (!wholeMac.value) return
        runCatching { outside.open() }.onFailure { LogBus.e(null, "${it.message}") }
    }

    fun closeWayOut() = outside.close()

    fun checkWayOut() {
        runCatching { outside.check() }.onFailure { LogBus.e(null, "${it.message}") }
    }

    /** After a crash: puts back what Tunely had changed on this Mac. */
    fun recover() {
        XrayProcess.stopLeftovers(xrayProgram)
        runCatching { systemProxy.restore() }.onFailure { LogBus.w(null, "${it.message}") }
    }

    override fun encrypt(plain: ByteArray): ByteArray = box.encrypt(plain)
    override fun decrypt(data: ByteArray): ByteArray = box.decrypt(data)

    @Synchronized
    override fun setting(name: String, default: Int): Int = readSettings().getProperty(name)?.toIntOrNull() ?: default

    @Synchronized
    override fun setSetting(name: String, value: Int) {
        val all = readSettings().apply { setProperty(name, value.toString()) }
        settings.outputStream().use { all.store(it, null) }
    }

    private fun readSettings() = Properties().apply { if (settings.exists()) settings.inputStream().use { load(it) } }

    override fun asset(name: String): InputStream =
        MacHost::class.java.getResourceAsStream("/$name") ?: throw IOException("$name is missing from this build")

    override fun alert(id: Int, title: String, text: String) {
        alerts.tryEmit(Alert(title, text))
    }

    override fun ask(profile: Profile, title: String, hint: String): String? = ask(profile, title, hint, emptyList())

    override fun ask(profile: Profile, title: String, hint: String, choices: List<String>): String? {
        val answer = ArrayBlockingQueue<Optional<String>>(1)
        val q = Question(profile, title, hint, choices) { answer.offer(Optional.ofNullable(it)) }
        _questions.update { it + q }
        try {
            alert(0, profile.displayName, hint.ifBlank { title })
            val given = answer.poll(ANSWER_MINUTES, TimeUnit.MINUTES) ?: throw VpnConfigException("The server asked for \"$title\" and got no answer")
            return given.orElse(null)
        } finally {
            _questions.update { it - q }
        }
    }

    override fun tell(profile: Profile, title: String, text: String, copy: String) {
        lateinit var q: Question
        q = Question(profile, title, text, told = true, copy = copy) { _questions.update { it - q } }
        _questions.update { it + q }
        alert(0, profile.displayName, text)
    }

    override fun enough(profile: Profile) {
        _questions.value.filter { it.profile.id == profile.id }.forEach { it.answer(null) }
    }

    override fun xray(onMessage: (String) -> Unit): XrayCore = XrayProcess(xrayProgram, onMessage)

    private val keyhanProgram = File(xrayProgram.parentFile, "keyhan/keyhan-mac")

    /** Not in a build made on a Mac by mac/build.sh: its small Linux takes a Linux to build. */
    val hasKeyhan: Boolean get() = File(keyhanProgram.parentFile, "linux/initrd.gz").isFile

    override fun keyhan(profile: Profile, socksPort: Int, onDns: (List<String>) -> Unit): Link {
        if (!hasKeyhan) throw KeyhanException("This build of Tunely does not include Keyhan. The one from GitHub does")
        return KeyhanLink(listOf(keyhanProgram.path), File(files, "keyhan-console.log"), profile, socksPort, this, onDns)
    }

    private val found = ConcurrentHashMap<String, String>()

    override fun lookup(name: String): String? {
        if (Socks5Client.isIpLiteral(name)) return name.takeIf { ':' !in it }
        val ip = try {
            // While the VPN is up, the Mac's own DNS leads into it.
            if (Net.outside > 0) {
                val settings = DnsSettings(DnsRoute.DIRECT, MacNetwork.read()?.dns.orEmpty(), cache = false)
                DnsWire.addresses(DnsResolver.resolve(DnsWire.query(name, DnsWire.TYPE_A, 0x4B48), settings, useCache = false).first).firstOrNull { ':' !in it }
            } else InetAddress.getAllByName(name).firstOrNull { it is Inet4Address }?.hostAddress
        } catch (e: Exception) {
            LogBus.w(null, "$name: ${e.message}")
            null
        }
        if (ip != null) found[name] = ip
        return ip ?: found[name]
    }

    /** Addresses that need a route beside the VPN, because what connects to them can't choose its way. */
    private var beside: List<String> = emptyList()

    @Synchronized
    override fun reachBeside(servers: List<String>) {
        val now = servers.distinct().sorted()
        if (now == beside) return
        beside = now
        refreshVpn()
    }

    @Synchronized
    override fun vpnUp(profile: Profile, socksPort: Int) {
        if (_route.value.ownerId == profile.id && routedTo == socksPort) return
        dropRoute()
        GeoRules.sync()
        val whole = wholeMac.value
        val f = newFront(socksPort).start()
        try {
            if (whole) vpn.up(answersNames(profile), range(profile), beside, apps()) else systemProxy.set(f.port)
        } catch (e: Exception) {
            f.close()
            LogBus.w(profile, "${e.message}")
            _route.update { it.copy(problems = it.problems + (profile.id to e.message.orEmpty())) }
            return
        }
        front = f
        routedTo = socksPort
        looks.reset()
        _route.update { SystemRoute(profile.id, it.problems - profile.id) }
        LogBus.ok(profile, if (whole) "This Mac now goes through this connection" else "The apps on this Mac that follow its proxy settings now go through this connection")
        meter.start()
    }

    /** Names are looked up at the other end, unless the user chose DNS servers. Keyhan always has its own. */
    private fun answersNames(p: Profile) = p.isKeyhan || Store.effectiveDns().route == DnsRoute.REMOTE

    /** Where apps with a rule of their own go. Their traffic comes from the VPN with a place in this list, counted from 1. */
    @Volatile private var appTargets: List<String> = emptyList()

    /** The programs with a rule of their own, by their target's place in [appTargets]. */
    private fun apps(): Map<Int, List<String>> {
        val routes = Store.vault.value.appRoutes
        // Tunely looks for new versions of itself and of its lists, also while all others are blocked.
        val self = if (routes.othersBlocked) Updates.runningApp()?.path else null
        val all = (if (self == null) emptyMap() else mapOf(self to SiteRules.VPN)) + routes.apps
        val targets = all.values.distinct().sorted().take(MAX_TARGETS)
        appTargets = targets
        return targets.withIndex().associate { (i, t) -> i + 1 to all.filterValues { it == t }.keys.sorted().flatMap(MacApps::programs).distinct() }
    }

    private fun range(p: Profile) = when {
        !Store.vault.value.bypassLan -> Vpn.Range.ALL
        p.isKeyhan || Store.vault.value.privateInVpn -> Vpn.Range.COMPANY
        else -> Vpn.Range.INTERNET
    }

    /** A setting that the tunnel depends on changed: makes it again. */
    @Synchronized
    fun refreshVpn() {
        val p = _route.value.ownerId?.let(Store::profile) ?: return
        if (wholeMac.value) runCatching { vpn.up(answersNames(p), range(p), beside, apps()) }.onFailure { lost(p, "${it.message}") }
    }

    /** Looks whether the tunnel is still there. */
    @Synchronized
    fun checkVpn() {
        val p = _route.value.ownerId?.let(Store::profile) ?: return
        if (wholeMac.value) vpn.problem?.let { lost(p, it) }
    }

    private val looks = Looks()

    /**
     * Sends something through the tunnel, as a program would, and makes the tunnel again when it stops
     * arriving. The connection's own checks don't use the tunnel, so they see nothing of that.
     */
    fun checkTraffic() {
        val before = synchronized(this) { front }
        if (before == null || !wholeMac.value) return
        val arrives = arrives()
        synchronized(this) {
            // Something else may have made it again while this was waiting.
            if (front !== before || !looks.stuck(arrives)) return
            val p = _route.value.ownerId?.let(Store::profile) ?: return
            LogBus.w(p, "No traffic gets through the VPN any more, making it again")
            before.close()
            front = null
            try {
                front = newFront(routedTo).start()
                vpn.up(answersNames(p), range(p), beside, apps())
            } catch (e: Exception) {
                lost(p, "${e.message}")
            }
        }
    }

    /** Whether something sent through the tunnel gets to the proxy behind it. */
    fun arrives(): Boolean = runCatching {
        Socket(Proxy.NO_PROXY).use { s ->
            s.connect(InetSocketAddress(VpnConfig.DNS_V4, DnsFront.CHECK_PORT), CHECK_MS)
            s.soTimeout = CHECK_MS
            s.getInputStream().readNBytes(DnsFront.CHECK_ANSWER.size).contentEquals(DnsFront.CHECK_ANSWER)
        }
    }.getOrDefault(false)

    private fun newFront(socksPort: Int) =
        DnsFront(socksPort, listenPort = if (wholeMac.value) vpn.port else 0, appTarget = { appTargets.getOrNull(it.toInt() - 1) }, othersTarget = ::othersTarget)

    /** Where apps go that nothing was chosen for. Null for the usual way, and while apps can't be told apart. */
    private fun othersTarget(): String? {
        val routes = Store.vault.value.appRoutes
        return if (!wholeMac.value) null else if (routes.othersBlocked) AppRoutes.BLOCK else if (routes.onlyListed) AppRoutes.DIRECT else null
    }

    private fun lost(p: Profile, why: String) {
        LogBus.e(p, "This Mac no longer goes through this connection. $why")
        alert(1, "The VPN stopped", "This Mac's traffic goes out directly now. Connect again")
        dropRoute()
        _route.update { it.copy(problems = it.problems + (p.id to why)) }
    }

    /** The tunnel or the proxy settings stay, so apps wait for the connection instead of going around it. */
    override fun vpnWait(profileId: String) = Unit

    @Synchronized
    override fun vpnDown(profileId: String) {
        _route.update { it.copy(problems = it.problems - profileId) }
        if (_route.value.ownerId == profileId) dropRoute()
    }

    @Synchronized
    fun dropRoute() {
        if (_route.value.ownerId != null) {
            meter.stop()
            runCatching { if (wholeMac.value) vpn.down() else systemProxy.restore() }.onFailure { LogBus.e(null, "${it.message}") }
        }
        front?.close()
        front = null
        routedTo = 0
        _route.update { it.copy(ownerId = null) }
    }

    /** Tunely ends. */
    fun close() {
        dropRoute()
        vpn.close()
        outside.close()
    }

    private companion object {
        const val WHOLE_MAC = "wholeMac"
        const val ANSWER_MINUTES = 5L
        /** What vpn.sh takes. */
        const val MAX_TARGETS = 99
        const val CHECK_MS = 5_000
    }
}

/** What to think of a series of looks at whether traffic gets through the tunnel. */
class Looks {
    private var worked = false
    private var missed = 0
    private var again = 0

    /** For a new tunnel. */
    fun reset() {
        worked = false
        missed = 0
        again = 0
    }

    /**
     * Whether to make the tunnel again, after a look that found [arrives]. Not at the first miss, only if
     * it ever worked, and not without end: something on this Mac may keep just the looks out.
     */
    fun stuck(arrives: Boolean): Boolean {
        if (arrives) {
            worked = true
            missed = 0
            again = 0
            return false
        }
        if (!worked || ++missed < MISSES || again >= TRIES) return false
        missed = 0
        again++
        return true
    }

    private companion object {
        const val MISSES = 2
        const val TRIES = 3
    }
}
