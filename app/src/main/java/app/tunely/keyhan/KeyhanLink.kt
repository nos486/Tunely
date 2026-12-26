package app.tunely.keyhan

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import app.tunely.data.KeyhanLogin
import app.tunely.data.KeyhanServer
import app.tunely.data.LogBus
import app.tunely.data.Net
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.service.ForwardStatus
import app.tunely.service.Link
import app.tunely.tunnel.Netstack
import app.tunely.vpn.PinnedNetworks
import app.tunely.vpn.VpnBridge
import app.tunely.vpn.VpnUpstream
import com.ppnetsec.corejni.CoreJniWrapper
import java.io.IOException
import java.net.Inet4Address
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * A Keyhan Enterprise VPN connection, made by Keyhan's own library: it signs in, talks to the
 * server and carries IP packets. [Netstack] turns those into a SOCKS5 proxy on [socksPort], so
 * Keyhan runs like Tunely's other connections, next to a V2Ray one.
 *
 * The library's own socket to the server is kept outside any VPN or wall Tunely has up (see the
 * sign-in loop), the way the official app does, so the sign-in is not swallowed by the tunnel.
 */
class KeyhanLink(
    private val ctx: Context,
    private val profile: Profile,
    private val socksPort: Int,
    /** The DNS servers used inside the tunnel, once known. */
    private val onDns: (List<String>) -> Unit = {},
) : Link {
    private sealed interface Event {
        data class SignedIn(val userId: Long) : Event
        data class Failed(val code: Long) : Event
        data class Lost(val retry: Boolean) : Event
        data object Cancelled : Event
        data object Closed : Event
    }

    private val login: KeyhanLogin = profile.keyhan ?: KeyhanLogin()
    private val guard = CrashGuard(ctx)
    private val events = LinkedBlockingQueue<Event>()
    private val stopped = CountDownLatch(1)

    /** Held for every call into the library, so [close] never runs in the middle of one. */
    private val calls = Any()
    private var core: CoreJniWrapper? = null
    private var pair: LongArray? = null
    private var holdsSlot = false
    private var moduleOpen = false
    private var tunnelOpen = false
    private var libraryHasFd = false
    private var signInReady = false
    private var signInStarted = false
    /** The proxy's id in [Netstack], or 0. */
    private var netstack = 0

    @Volatile private var closed = false
    @Volatile private var up = false
    @Volatile override var endReason: String? = null
        private set

    override fun connect() {
        if (login.params.isEmpty()) throw KeyhanException("Choose your Keyhan licence file")
        if (login.servers.isEmpty()) throw KeyhanException("The licence file names no server")

        // Reconnecting: the previous link may still be saying goodbye to the server.
        if (!slot.tryAcquire(20, TimeUnit.SECONDS)) throw IOException("The previous Keyhan connection is still closing")
        synchronized(calls) {
            if (closed) {
                slot.release()
                throw IOException("Closed")
            }
            holdsSlot = true
        }
        if (guard.tripped()) throw KeyhanException("Keyhan's library stopped the app last time, so it was left off. Connect it again to retry")
        guard.signingIn()
        KeyhanSupport.problem()?.let { throw KeyhanException(it) }

        // Only the servers left on in the list; if the user turned them all off, fall back to all.
        val chosen = login.servers.filter { it.enabled }.ifEmpty { login.servers }
        val servers = resolve(if (login.random) chosen.shuffled() else chosen)
        val localIp = login.localIp.ifBlank { "10.2.0.${Random.nextInt(1, 255)}" }
        open(localIp)
        signIn(servers)
        startProxy(localIp)
        guard.connected()
        up = true
    }

    private fun resolve(servers: List<KeyhanServer>): List<Pair<KeyhanServer, String>> {
        var last: Exception? = null
        val found = servers.mapNotNull { s ->
            try {
                (Net.resolve(s.address) as? Inet4Address)?.hostAddress?.let { s to it }
            } catch (e: Exception) {
                last = e
                null
            }
        }
        if (found.isEmpty()) throw IOException("Could not find the address of the Keyhan server", last)
        return found
    }

    /** Runs [block] with the library, unless this link was closed meanwhile. */
    private fun <T> call(block: (CoreJniWrapper) -> T): T = synchronized(calls) {
        if (closed) throw IOException("Closed")
        block(core ?: throw IOException("Not started"))
    }

    private fun open(localIp: String) {
        synchronized(calls) {
            if (closed) throw IOException("Closed")
            val c = CoreJniWrapper(Callbacks())
            val v = login.versionParts()
            if (!c.initialize(v[0], v[1], v[2], v[3], KeyhanSupport.logFile(ctx), LOG_SIZE)) throw IOException("Keyhan's library did not start")
            core = c
        }
        call { c ->
            c.kipsInit(localIp, login.clientPort).let { if (it != 0) throw IOException("Keyhan could not open its port ${login.clientPort} (error $it)") }
            tunnelOpen = true
            val p = Netstack.pair() ?: throw IOException("Could not create the packet sockets")
            pair = p
            libraryHasFd = true
            c.kipsStart(p[0].toInt()).let { if (it != 0) throw IOException("Keyhan could not start its tunnel (error $it)") }
        }
        call { c ->
            c.moduleInitialize(login.module, Base64.getDecoder().decode(login.params))
                .let { if (it != 0) throw KeyhanException("Keyhan does not accept this licence file (error $it)") }
            moduleOpen = true
            // Never tried again by itself: a wrong password could lock the licence.
            c.moduleLogin(profile.password.toByteArray()).let { if (it != 0) throw KeyhanException("Wrong Keyhan password (error $it)") }
        }
        call { c ->
            c.authenticationInit(CoreJniWrapper.AUTH_PRE_SHARED_KEY, localIp, login.machineId)
                .let { if (it != 0) throw IOException("Keyhan could not prepare the sign-in (error $it)") }
            signInReady = true
        }
    }

    private fun signIn(servers: List<Pair<KeyhanServer, String>>) {
        // The non-secret inputs we hand the library, so a failed sign-in can be compared with the
        // official app's settings. None of these is a password; the device and user ids are the same
        // ones shown in Advanced settings.
        LogBus.i(
            profile,
            "Keyhan inputs: client v${login.clientVersion}, client port ${login.clientPort}, " +
                "device ${"%016x".format(login.machineId)}, user ${login.userId}, " +
                "in-tunnel ${login.localIp.ifBlank { "auto" }}",
        )
        LogBus.i(profile, "Network: ${networkState()}")
        var problem = "No answer from the Keyhan server"
        for ((server, ip) in servers) {
            events.clear()
            LogBus.i(profile, "Signing in to ${server.name.ifBlank { "the Keyhan server" }} ($ip, id ${server.id})")
            val start = System.nanoTime()
            val sent = call { c ->
                signInStarted = true
                if (c.kipsChangeServer(ip) != 0) {
                    false
                } else {
                    // Keep the library's own socket to the server outside any VPN or wall Tunely has
                    // up, the way the official Keyhan app does; otherwise the sign-in is swallowed by
                    // the tunnel and the server never answers. A no-op when Tunely has no VPN up.
                    if (VpnBridge.hasVpn && !VpnBridge.protect(c.kipsGetSocket())) {
                        LogBus.w(profile, "Could not keep the Keyhan socket out of the VPN")
                    }
                    // Not on its only network means not at all.
                    PinnedNetworks.bind(c.kipsGetSocket(), profile.net)
                    c.authenticationStart(ip, server.id, login.userId) == 0
                }
            }
            if (!sent) {
                problem = "Keyhan could not reach its server"
                continue
            }
            val name = server.name.ifBlank { "the server" }
            when (val e = nextEvent()) {
                is Event.SignedIn -> return afterSignIn(e.userId, server)
                is Event.Failed -> {
                    if (e.code == CODE_CHANGE_PASSWORD) throw KeyhanException("The Keyhan server wants a new password. Change it in the Keyhan app, then choose the licence file here again")
                    // Code -1 isn't a documented reason; with a long, even wait it usually means the
                    // server never answered rather than that it turned the sign-in down.
                    problem = "No sign-in from $name after ${elapsed(start)} (code ${e.code})"
                }
                is Event.Lost -> {
                    problem = "The Keyhan server closed the connection"
                    if (!e.retry) throw KeyhanException(problem)
                }
                Event.Cancelled -> throw KeyhanException("Keyhan sign-in was cancelled")
                Event.Closed -> throw IOException("Closed")
                null -> problem = "No answer from $name after ${elapsed(start)}"
            }
            LogBus.w(profile, problem)
        }
        throw IOException(problem)
    }

    private fun elapsed(startNanos: Long): String = "${(System.nanoTime() - startNanos) / 1_000_000_000}s"

    /**
     * What the phone's networks look like as Keyhan signs in: the kind of each (wifi/cell/vpn), with
     * "+net" when it reports real internet and "*" on the active one, plus whether a VPN is up. A
     * server on a Wi-Fi with no internet is reachable only over that Wi-Fi, so this tells apart "the
     * socket went out the wrong network" from "a VPN swallowed it".
     */
    @Suppress("DEPRECATION")
    private fun networkState(): String {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return "unknown"
        val active = cm.activeNetwork
        val nets = runCatching {
            cm.allNetworks.joinToString(", ") { n ->
                val c = cm.getNetworkCapabilities(n)
                val kind = when {
                    c == null -> "?"
                    c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
                    c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                    c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
                    c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "eth"
                    else -> "other"
                }
                val net = if (c?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true) "+net" else "-net"
                kind + net + if (n == active) "*" else ""
            }
        }.getOrDefault("?")
        return "[$nets]; Tunely VPN up: ${VpnBridge.hasVpn}"
    }

    /** The next event, or null when the server stays silent. Waits longer while the user has a question to answer. */
    private fun nextEvent(): Event? {
        val asked = System.nanoTime()
        while (true) {
            events.poll(1, TimeUnit.SECONDS)?.let { return it }
            val limit = if (KeyhanPrompts.waiting(profile.id)) PROMPT_TIMEOUT_S else ANSWER_TIMEOUT_S
            if (System.nanoTime() - asked > TimeUnit.SECONDS.toNanos(limit)) return null
        }
    }

    private var serverDns: List<String> = emptyList()

    private fun afterSignIn(userId: Long, server: KeyhanServer) {
        KeyhanPrompts.clear(profile.id)
        call { c ->
            c.getKipsPolicies()?.let { p ->
                val code = c.kipsAddSimplePolicies(userId, p.simplePolicies, p.pat)
                if (code != 0) LogBus.w(profile, "Keyhan could not apply the server's rules (error $code)")
            }
            val policies = c.getClientPolicies()
            serverDns = policies?.dns.orEmpty()
            val neighbors = c.getServerNeighborPolicies()
            val fromServer = neighbors?.servers.orEmpty().filterNotNull()
                .filter { !it.address.isNullOrBlank() }
                .map { KeyhanServer(it.address!!, it.id, it.name.orEmpty()) }
            // For the next connection, as Keyhan's own app does. The list the server gives refreshes
            // what we have, but keeps the user's on/off choices and anything they added by hand.
            Store.updateKeyhan(profile.id, login.params) { l ->
                l.copy(
                    localIp = policies?.localIp?.takeIf { it.isNotBlank() } ?: l.localIp,
                    servers = mergeServers(l.servers, fromServer),
                    random = if (fromServer.isEmpty()) l.random else neighbors?.random == true,
                    lastServerId = server.id,
                    lastServerAddress = server.address,
                )
            }
        }
    }

    private fun startProxy(localIp: String) {
        val dns = login.dnsServers.ifEmpty { serverDns }
        val direct = if (dns.isEmpty()) phoneDns() else emptyList()
        synchronized(calls) {
            if (closed) throw IOException("Closed")
            val fd = pair!![1].toInt()
            val id = Netstack.start(fd, localIp, MTU, socksPort, dns.toTypedArray(), direct.toTypedArray())
            if (id < 0) throw IOException("Port $socksPort on this phone is in use, so Keyhan's proxy can't start (error ${-id})")
            netstack = id
        }
        onDns(dns)
    }

    /** The phone's own DNS servers, for when neither the server nor the user names any. */
    private fun phoneDns(): List<String> {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val found = cm.getLinkProperties(cm.activeNetwork)?.dnsServers.orEmpty().filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }
        return found.ifEmpty { listOf("1.1.1.1", "8.8.8.8") }
    }

    override fun startForwards(): Map<String, ForwardStatus> = emptyMap()
    override fun retryFailed(current: Map<String, ForwardStatus>) = current

    override fun isAlive(): Boolean {
        if (closed || !up) return false
        while (true) {
            val e = events.poll() ?: return true
            if (e is Event.SignedIn) continue // signed in again by itself
            if (e is Event.Lost && !e.retry) endReason = "The Keyhan server ended the connection"
            return false
        }
    }

    @Volatile private var lastStats = longArrayOf(0, 0)

    private fun stats(): LongArray {
        synchronized(calls) { if (netstack != 0) Netstack.stats(netstack)?.let { lastStats = it } }
        return lastStats
    }

    override val sent: Long get() = stats()[0]
    override val received: Long get() = stats()[1]

    override fun vpnUpstream(): VpnUpstream = VpnUpstream.Socks(socksPort)

    /** Signs out and frees the library for the next link. Blocks for up to a few seconds. */
    override fun close() {
        closed = true
        up = false
        events.offer(Event.Closed)
        KeyhanPrompts.clear(profile.id)
        synchronized(calls) {
            if (netstack != 0) Netstack.stop(netstack)
            netstack = 0
            core?.let { c ->
                if (signInStarted) {
                    c.authenticationStop()
                    if (!awaitStopped()) LogBus.w(profile, "Keyhan did not confirm the sign-out")
                }
                if (signInReady) c.authenticationCleanup()
                if (moduleOpen) c.moduleLogout()
                if (tunnelOpen) c.kipsFinish()
                c.finish()
            }
            core = null
            signInStarted = false
            signInReady = false
            moduleOpen = false
            tunnelOpen = false
            pair?.let { p ->
                Netstack.release(p[1].toInt(), 0)
                Netstack.release(p[0].toInt(), p[2])
            }
            pair = null
            if (holdsSlot) {
                guard.finished()
                slot.release()
            }
            holdsSlot = false
        }
    }

    private fun awaitStopped(): Boolean = try {
        stopped.await(5, TimeUnit.SECONDS)
    } catch (_: InterruptedException) {
        false
    }

    private inner class Callbacks : CoreJniWrapper.Listener {
        override fun onSignedIn(server: String, userId: Long) = guard("onSignedIn") { events.offer(Event.SignedIn(userId)) }
        override fun onSignInFailed(server: String, code: Long) = guard("onSignInFailed") { events.offer(Event.Failed(code)) }
        override fun onStopped() = guard("onStopped") { stopped.countDown() }
        override fun onDisconnected(server: String, retry: Boolean) = guard("onDisconnected") { events.offer(Event.Lost(retry)) }

        override fun onTextWanted(title: String, hint: String, timeoutSeconds: Int) = guard("onTextWanted") {
            ask(KeyhanPrompt.Text(profile.id, title.ifBlank { "Keyhan" }, hint) { answer { c -> c.setDialogGetStringResult(it) } })
        }

        override fun onCodeWanted(phoneNumber: String, type: String, secondsForNewCode: Int) = guard("onCodeWanted") {
            ask(KeyhanPrompt.Text(profile.id, "Keyhan code", if (phoneNumber.isBlank()) "Enter the code" else "Enter the code sent to $phoneNumber", isCode = true) { text ->
                if (text == null) events.offer(Event.Cancelled) else answer { c -> c.setOtpValue(text) }
            })
        }

        override fun onMethodWanted(methods: Int) = guard("onMethodWanted") {
            ask(KeyhanPrompt.Method(profile.id, methods) { m -> if (m == null) events.offer(Event.Cancelled) else answer { c -> c.setAuthenticationMethod(m) } })
        }

        override fun onPushSent() = guard("onPushSent") {
            ask(KeyhanPrompt.Info(profile.id, "Approve the sign-in", "Keyhan sent a request to your authenticator app. Approve it there."))
        }

        override fun onRegistrationCode(code: String) = guard("onRegistrationCode") {
            ask(KeyhanPrompt.Info(profile.id, "Register this phone", "Add this code to your authenticator app, then enter the code it shows.", copy = code))
        }

        override fun onLog(level: Int, message: String) = guard("onLog") {
            if (message.isNotBlank()) LogBus.i(profile, "Keyhan: ${message.trim().take(300)}")
        }

        /**
         * The library calls these on its own native threads, where an uncaught Kotlin exception
         * would bring the whole app down. Catch and log instead, so a bug here is visible on the
         * Logs screen rather than fatal.
         */
        private inline fun guard(what: String, block: () -> Unit) {
            try {
                block()
            } catch (t: Throwable) {
                runCatching { LogBus.e(profile, "Keyhan $what failed: ${t.javaClass.simpleName}: ${t.message}") }
            }
        }

        private fun ask(p: KeyhanPrompt) {
            if (!closed) KeyhanPrompts.show(ctx, profile, p)
        }

        /** The user's answer, on the UI thread, goes to the library from a thread of its own. */
        private fun answer(send: (CoreJniWrapper) -> Unit) {
            Thread({ runCatching { call(send) } }, "keyhan-answer").start()
        }
    }

    companion object {
        /** The library keeps its state in globals, so one link uses it at a time. */
        private val slot = Semaphore(1)

        private const val MTU = 1300
        private const val LOG_SIZE = 100
        private const val ANSWER_TIMEOUT_S = 60L
        private const val PROMPT_TIMEOUT_S = 300L
        private const val CODE_CHANGE_PASSWORD = 258L
    }
}

/**
 * The server list to keep for next time: the one the server reports, matched to what we already have
 * by address. For a server we know, the server's id and name win (they are authoritative and keep the
 * names in step with the official app), but the user's on/off choice is kept. Servers at new
 * addresses are added, enabled. A server the user added that the list no longer names is left in
 * place, so hand edits are never lost.
 */
internal fun mergeServers(existing: List<KeyhanServer>, fromServer: List<KeyhanServer>): List<KeyhanServer> {
    if (fromServer.isEmpty()) return existing
    val byAddress = fromServer.associateBy { it.address }
    val refreshed = existing.map { e -> byAddress[e.address]?.let { e.copy(id = it.id, name = it.name) } ?: e }
    val known = existing.map { it.address }.toSet()
    return refreshed + fromServer.filter { it.address !in known }
}
