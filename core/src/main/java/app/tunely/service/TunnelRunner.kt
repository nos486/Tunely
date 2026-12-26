package app.tunely.service

import app.tunely.Attention
import app.tunely.Host
import app.tunely.data.Kind
import app.tunely.data.LogBus
import app.tunely.data.NetCopy
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.keyhan.KeyhanException
import app.tunely.ssh.TunnelSession
import app.tunely.ssh.formatBytes
import app.tunely.ssh.LocalSocksServer
import app.tunely.tunnel.VpnConfigException
import app.tunely.tunnel.vpnLink
import app.tunely.vpn.DnsResolver
import app.tunely.vpn.Socks5Client
import app.tunely.xray.XrayLinks
import app.tunely.xray.XrayConfigException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.thread

object Backoff {
    /** 2 s, 4 s, 8 s, 16 s, 30 s, then every 60 s. */
    fun delayFor(attempt: Int): Long = when (attempt) {
        0, 1 -> 2_000L
        2 -> 4_000L
        3 -> 8_000L
        4 -> 16_000L
        5 -> 30_000L
        else -> 60_000L
    }
}

/**
 * Keeps one connection of the running chain up: connect, watch, reconnect with backoff.
 *
 * Every connection offers a SOCKS5 proxy on 127.0.0.1:[proxyPort] for the runner's whole life
 * (Xray's inbound, or for SSH a proxy whose connections are SSH channels). The next connection in
 * the chain connects through it, other apps can use it, and with [vpn] the Android VPN sends the
 * phone's traffic into it. The port does not change on reconnect, so whatever sits on top of this
 * connection just sees a short gap.
 */
class TunnelRunner(
    val profileId: String,
    private val scope: CoroutineScope,
    val proxyPort: Int,
    /** The proxy of the connection below in the chain, or 0 to connect directly. */
    private val viaPort: Int,
    private val vpn: Boolean,
    /** The connection below in the chain, for messages. */
    private val viaName: String? = null,
    /** True when the connection below is SSH, whose proxy carries TCP only. */
    private val viaSsh: Boolean = false,
    /** What this is known by in [TunnelHub] and to [onGiveUp]. Another than [profileId] if it is a second run of the connection (see [NetCopy]). */
    private val key: String = profileId,
    /** Why it makes no sense to connect now, such as "Waiting for Wi-Fi", or null. After that, a [kick] is needed. */
    private val waitsFor: () -> String? = { null },
    /** Called when the runner stops for good (login or host key problem) and waits for the user. */
    private val onGiveUp: (String) -> Unit = {},
) {
    /** The first run has the VPN, the server's ports and its place in the chain. This one only carries traffic. */
    private val copy = key != profileId

    private fun profile(): Profile? = Store.profile(profileId)?.let { if (copy) it.copy(forwards = emptyList()) else it }

    private var job: Job? = null
    private val kicks = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var current: Link? = null
    /** SSH: the proxy on [proxyPort], kept across reconnects; it uses whichever session is current. */
    private var sshProxy: LocalSocksServer? = null

    fun start() {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) { loop() }
    }

    /** Drop the current connection and reconnect right away (network changed, user asked). */
    fun kick() {
        kicks.trySend(Unit)
    }

    fun stop() {
        job?.cancel()
        job = null
        val s = current
        current = null
        if (s != null) thread(isDaemon = true) { s.close() }
        sshProxy?.close()
        sshProxy = null
        if (!copy) Host.current.vpnDown(profileId)
        TunnelHub.update(key) { TunnelStatus() }
    }

    private suspend fun loop() {
        val first = profile() ?: return
        TunnelHub.update(key) { it.copy(proxyPort = proxyPort) }
        if (first.isKeyhan && viaPort > 0) {
            // Its library opens UDP sockets of its own, which can't be sent through a proxy.
            fail(first, "Keyhan connects directly, so it can't start on top of ${viaName ?: "another connection"}. To use both, start the other one as VPN and choose apps for Keyhan")
            return
        }
        if (first.isSsh && sshProxy == null) {
            val srv = LocalSocksServer("127.0.0.1", proxyPort, first) { (current as? TunnelSession)?.target }
            try {
                srv.start()
                sshProxy = srv
            } catch (e: Exception) {
                fail(first, "Port $proxyPort is in use, so the proxy can't start. Pick another port in this connection's settings")
                return
            }
        }
        var attempt = 0
        while (currentCoroutineContext().isActive) {
            val profile = profile() ?: return
            val missing = waitsFor()
            if (missing != null) {
                LogBus.i(profile, missing)
                TunnelHub.update(key) { it.copy(phase = Phase.RECONNECTING, message = missing, nextRetryAt = 0, forwards = emptyMap()) }
                kicks.receive()
                attempt = 0
                continue
            }
            val chain = Store.chainFor(profile)
            if (chain == null) {
                fail(profile, "A jump host of this server was deleted. Edit the route.")
                return
            }
            TunnelHub.update(key) {
                it.copy(
                    phase = Phase.CONNECTING,
                    message = "Connecting to ${profile.host.ifBlank { profile.displayName }}",
                    hops = chain.map { h -> h.displayName },
                    hopsOk = 0,
                    nextRetryAt = 0,
                    forwards = emptyMap(),
                    sent = 0,
                    received = 0,
                )
            }
            LogBus.i(profile, "Connecting " + chain.joinToString(" → ") { it.address })

            if (viaPort > 0 && attempt == 0) LogBus.i(profile, "Going through ${viaName ?: "the connection below"} (127.0.0.1:$viaPort)")
            var serverIp: String? = null
            if (profile.isXray && viaSsh) {
                val node = runCatching { XrayLinks.parse(profile.xrayLink) }.getOrNull()
                // Xray reaches the V2Ray server through the SSH proxy, which carries TCP only.
                val udp = node?.udpTransport()
                if (udp != null) {
                    fail(profile, "This V2Ray link uses $udp, which runs over UDP and can't go through SSH ($viaName). Put a V2Ray connection below it instead, or use a TCP transport")
                    return
                }
                // Over SSH, the SSH server would look the name up with its own DNS, which may lie
                // (Iranian resolvers answer blocked names with a fake address). Look it up ourselves,
                // with encrypted DNS through the same SSH connection, and dial the address.
                if (node != null && !Socks5Client.isIpLiteral(node.host)) {
                    serverIp = withContext(Dispatchers.IO) {
                        try {
                            val (ip, by) = DnsResolver.lookupThrough(node.host, viaPort)
                            LogBus.i(profile, "${node.host} is $ip (asked $by through ${viaName ?: "SSH"})")
                            ip
                        } catch (e: Exception) {
                            LogBus.w(profile, "Could not look up ${node.host} through ${viaName ?: "SSH"} (${e.message}). Leaving it to the SSH server's DNS")
                            null
                        }
                    }
                }
            }

            val session: Link = when (profile.kind) {
                Kind.XRAY -> XrayLink(profile, proxyPort, viaPort, serverIp) { ms -> TunnelHub.update(key) { it.copy(latencyMs = ms) } }
                Kind.KEYHAN -> Host.current.keyhan(profile, proxyPort) { dns -> TunnelHub.update(key) { it.copy(dns = dns) } }
                Kind.OPENVPN, Kind.ANYCONNECT, Kind.L2TP, Kind.SSTP, Kind.WIREGUARD, Kind.IKEV2 -> vpnLink(profile, proxyPort, viaPort, viaSsh, ask = true)
                Kind.SSH -> TunnelSession(profile, chain, viaPort) { n -> TunnelHub.update(key) { it.copy(hopsOk = n) } }
            }
            current = session
            var kicked = false
            try {
                runInterruptible { session.connect() }
                if (!profile.isSsh) TunnelHub.update(key) { it.copy(hopsOk = chain.size) }
                while (kicks.tryReceive().isSuccess) { /* drop kicks that came in while connecting */ }
                var forwards = session.startForwards()
                val connectedAt = System.currentTimeMillis()
                TunnelHub.update(key) {
                    it.copy(phase = Phase.CONNECTED, message = "", since = connectedAt, forwards = forwards, lastError = "")
                }
                LogBus.ok(profile, "Tunnel up, ${forwards.count { it.value.ok }} of ${forwards.size} forwards ready")
                if (vpn) Host.current.vpnUp(profile, proxyPort)

                var lastRetry = connectedAt
                while (true) {
                    if (kickedMeanwhile()) {
                        kicked = true
                        LogBus.i(profile, "Reconnecting now")
                        break
                    }
                    if (!session.isAlive()) {
                        session.endReason?.let {
                            fail(profile, it)
                            return
                        }
                        LogBus.w(profile, "Connection lost")
                        break
                    }
                    session.rest(!Attention.screenOn)
                    if (Attention.watched.value) {
                        val sent = session.sent
                        val received = session.received
                        TunnelHub.update(key) {
                            if (it.sent == sent && it.received == received) it else it.copy(sent = sent, received = received, countedAt = System.currentTimeMillis())
                        }
                    }
                    val now = System.currentTimeMillis()
                    val retryEvery = if (now - connectedAt < 70_000) 10_000 else 60_000
                    if (forwards.values.any { !it.ok } && now - lastRetry >= retryEvery) {
                        lastRetry = now
                        forwards = session.retryFailed(forwards)
                        val snapshot = forwards
                        TunnelHub.update(key) { it.copy(forwards = snapshot) }
                    }
                }
                LogBus.i(profile, "This connection sent ${formatBytes(session.sent)}, received ${formatBytes(session.received)}")
                if (System.currentTimeMillis() - connectedAt > 60_000) attempt = 0
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = friendly(e)
                if (isFatal(e)) {
                    fail(profile, msg)
                    return
                }
                LogBus.e(profile, msg)
                TunnelHub.update(key) { it.copy(lastError = msg) }
            } finally {
                if (!copy) Host.current.vpnWait(profileId)
                withContext(NonCancellable) { session.close() }
                if (current === session) current = null
            }

            TunnelHub.update(key) { it.copy(reconnects = it.reconnects + 1) }
            if (kicked) {
                attempt = 0
                delay(500)
                continue
            }
            attempt++
            val wait = Backoff.delayFor(attempt)
            TunnelHub.update(key) {
                it.copy(phase = Phase.RECONNECTING, message = "", nextRetryAt = System.currentTimeMillis() + wait, forwards = emptyMap())
            }
            LogBus.i(profile, "Retrying in ${wait / 1000} s (attempt $attempt)")
            withTimeoutOrNull(wait) { kicks.receive() }
        }
    }

    /**
     * Waits until the next look at the connection, and returns true if it was told to reconnect before
     * that. Every second while someone watches the numbers, starting as soon as they do.
     */
    private suspend fun kickedMeanwhile(): Boolean {
        if (Attention.watched.value) return withTimeoutOrNull(LOOK_MS) { kicks.receive() } != null
        return withTimeoutOrNull(UNSEEN_LOOK_MS) {
            coroutineScope {
                val watched = async { Attention.watched.first { it } }
                select {
                    kicks.onReceive { true }
                    watched.onAwait { false }
                }.also { watched.cancel() }
            }
        } ?: false
    }

    /** Stop retrying: mark the tunnel off and wait until the user fixes it and turns it on again. */
    private fun fail(profile: Profile, msg: String) {
        LogBus.e(profile, "$msg. Not retrying until you turn it on again.")
        if (!copy) {
            Store.removeFrom(profileId)
            Host.current.vpnDown(profileId)
        }
        TunnelHub.update(key) { it.copy(phase = Phase.ERROR, message = msg, lastError = msg, forwards = emptyMap(), nextRetryAt = 0) }
        Host.current.alert(profileId.hashCode(), profile.displayName, "$msg. Tunely stopped retrying.")
        onGiveUp(key)
    }

    companion object {
        private const val LOOK_MS = 1_000L
        private const val UNSEEN_LOOK_MS = 5_000L

        private val fatalMarkers = listOf(
            "Auth fail",
            "Auth cancel",
            "Too many authentication failures",
            "Permission denied",
            "USERAUTH fail",
            "HostKey has been changed",
            "invalid privatekey",
            "no private key set",
        )

        fun isFatal(e: Throwable): Boolean {
            if (e is XrayConfigException || e is KeyhanException || e is VpnConfigException) return true
            var t: Throwable? = e
            while (t != null) {
                val m = t.message.orEmpty()
                if (fatalMarkers.any { m.contains(it, ignoreCase = true) }) return true
                t = t.cause
            }
            return false
        }

        fun friendly(e: Throwable): String {
            val m = e.message.orEmpty()
            val cause = e.cause
            return when {
                e is XrayConfigException || e is KeyhanException || e is VpnConfigException -> m
                m.contains("Auth fail", true) || m.contains("Auth cancel", true) ||
                    m.contains("authentication failures", true) || m.contains("Permission denied", true) ->
                    "Login failed: check the username, password or key"
                m.contains("HostKey has been changed", true) ->
                    "Server identity changed. Connection blocked."
                m.contains("invalid privatekey", true) ->
                    "The private key could not be read (wrong format or passphrase)"
                cause is java.net.UnknownHostException || e is java.net.UnknownHostException ->
                    "Unknown host"
                cause is java.net.ConnectException || m.contains("Connection refused", true) ->
                    "Connection refused"
                cause is java.net.SocketTimeoutException || m.contains("timeout", true) ->
                    "Connection timed out"
                m.isNotBlank() -> m
                else -> e.javaClass.simpleName
            }
        }
    }
}
