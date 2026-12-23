package app.tunely.mac

import app.tunely.Host
import app.tunely.XrayCore
import app.tunely.data.LogBus
import app.tunely.data.Profile
import app.tunely.geo.GeoRules
import app.tunely.keyhan.KeyhanException
import app.tunely.service.Link
import app.tunely.tunnel.VpnConfigException
import app.tunely.vpn.DnsFront
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.Optional
import java.util.Properties
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** Something a server wants to know while signing in. [answer] takes null when the user cancels. */
class Question(val profile: Profile, val title: String, val hint: String, val answer: (String?) -> Unit)

class Alert(val title: String, val text: String)

/** Who the Mac's traffic goes through, and why it doesn't for a connection that should have it. */
data class SystemRoute(val ownerId: String? = null, val problems: Map<String, String> = emptyMap())

/**
 * What the shared part of Tunely (core) gets from macOS. There is no VPN here yet: a connection
 * started "for this Mac" goes into the system's proxy settings instead.
 */
class MacHost(
    override val files: File,
    private val xrayProgram: File,
    key: () -> ByteArray = KeychainKey(File(files, "vault.bin")).let { k -> { k.bytes } },
    private val systemProxy: SystemProxy = SystemProxy(File(files, "proxy-before.json")),
) : Host {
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

    init {
        files.mkdirs()
        if (!xrayProgram.canExecute()) xrayProgram.setExecutable(true)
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

    override fun ask(profile: Profile, title: String, hint: String): String? {
        val answer = ArrayBlockingQueue<Optional<String>>(1)
        val q = Question(profile, title, hint) { answer.offer(Optional.ofNullable(it)) }
        _questions.update { it + q }
        try {
            alert(0, profile.displayName, hint.ifBlank { title })
            val given = answer.poll(ANSWER_MINUTES, TimeUnit.MINUTES) ?: throw VpnConfigException("The server asked for \"$title\" and got no answer")
            return given.orElse(null)
        } finally {
            _questions.update { it - q }
        }
    }

    override fun xray(onMessage: (String) -> Unit): XrayCore = XrayProcess(xrayProgram, onMessage)

    override fun keyhan(profile: Profile, socksPort: Int, onDns: (List<String>) -> Unit): Link =
        throw KeyhanException("Keyhan does not work in Tunely for the Mac yet")

    @Synchronized
    override fun vpnUp(profile: Profile, socksPort: Int) {
        if (_route.value.ownerId == profile.id && routedTo == socksPort) return
        dropRoute()
        GeoRules.sync()
        val f = DnsFront(socksPort).start()
        try {
            systemProxy.set(f.port)
        } catch (e: Exception) {
            f.close()
            LogBus.w(profile, "${e.message}")
            _route.update { it.copy(problems = it.problems + (profile.id to e.message.orEmpty())) }
            return
        }
        front = f
        routedTo = socksPort
        _route.update { SystemRoute(profile.id, it.problems - profile.id) }
        LogBus.ok(profile, "The apps on this Mac that follow its proxy settings now go through this connection")
    }

    /** The proxy settings stay, so apps wait for the connection instead of going around it. */
    override fun vpnWait(profileId: String) = Unit

    @Synchronized
    override fun vpnDown(profileId: String) {
        _route.update { it.copy(problems = it.problems - profileId) }
        if (_route.value.ownerId == profileId) dropRoute()
    }

    @Synchronized
    fun dropRoute() {
        if (_route.value.ownerId != null) {
            runCatching { systemProxy.restore() }.onFailure { LogBus.e(null, "${it.message}") }
        }
        front?.close()
        front = null
        routedTo = 0
        _route.update { it.copy(ownerId = null) }
    }

    private companion object {
        const val ANSWER_MINUTES = 5L
    }
}
