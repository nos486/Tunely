package app.tunely.ssh

import app.tunely.data.AuthType
import app.tunely.data.Forward
import app.tunely.data.ForwardType
import app.tunely.data.KEEP_ALIVE_SEC
import app.tunely.data.LogBus
import app.tunely.data.Profile
import app.tunely.service.ForwardStatus
import app.tunely.service.Link
import app.tunely.vpn.VpnUpstream
import com.jcraft.jsch.JSch
import com.jcraft.jsch.ProxySOCKS5
import com.jcraft.jsch.Session
import com.jcraft.jsch.UIKeyboardInteractive
import com.jcraft.jsch.UserInfo

object JschSetup {
    /** Route Ed25519/Ed448/X25519 to the BouncyCastle implementations that ship with the app. */
    fun init() {
        fun has(name: String) = try { Class.forName(name); true } catch (_: Throwable) { false }
        if (!has("org.bouncycastle.math.ec.rfc8032.Ed25519")) return
        listOf(
            "ssh-ed25519" to "com.jcraft.jsch.bc.SignatureEd25519",
            "ssh-ed448" to "com.jcraft.jsch.bc.SignatureEd448",
            "keypairgen.eddsa" to "com.jcraft.jsch.bc.KeyPairGenEdDSA",
            "xdh" to "com.jcraft.jsch.bc.XDH",
        ).forEach { (k, v) -> if (has(v)) JSch.setConfig(k, v) }
    }
}

/**
 * One connection attempt: through every jump host in [chain] (like ssh -J), then the forwards.
 * The last item of [chain] is the target server. With [viaSocksPort], the first hop is reached
 * through that SOCKS5 proxy on 127.0.0.1 (the connection below this one in the running chain).
 */
class TunnelSession(
    private val profile: Profile,
    private val chain: List<Profile>,
    private val viaSocksPort: Int = 0,
    private val onHop: (Int) -> Unit = {},
) : Link {
    private val sessions = mutableListOf<Session>()
    private val socksServers = mutableListOf<LocalSocksServer>()
    @Volatile private var closed = false

    /** Bytes over the network for this connection, counted on the socket to the first hop. */
    val traffic = TrafficCounter()
    override val sent: Long get() = traffic.sent
    override val received: Long get() = traffic.received

    override fun connect() = connect(15_000)

    fun connect(timeoutMs: Int) {
        var via: Int? = null
        for (index in chain.indices) {
            val hop = chain[index]
            val alias = "${hop.host}:${hop.port}"
            val jsch = JSch()
            if (hop.authType == AuthType.KEY) {
                require(hop.privateKey.isNotBlank()) { "${hop.displayName}: no private key set" }
                val pass = hop.passphrase.takeIf { it.isNotEmpty() }?.toByteArray()
                jsch.addIdentity(hop.displayName, hop.privateKey.trim().toByteArray(), null, pass)
            }
            val viaPort = via
            val s = if (viaPort == null) jsch.getSession(hop.username, hop.host, hop.port)
            else jsch.getSession(hop.username, "127.0.0.1", viaPort)
            if (index == 0) {
                s.setSocketFactory(CountingSocketFactory(traffic, timeoutMs))
                if (viaSocksPort > 0) s.setProxy(ProxySOCKS5("127.0.0.1", viaSocksPort))
            }
            s.setHostKeyAlias(alias)
            s.setHostKeyRepository(TofuHostKeyRepository(alias, profile))
            s.setConfig("StrictHostKeyChecking", "yes")
            if (hop.authType == AuthType.KEY) {
                s.setConfig("PreferredAuthentications", "publickey")
            } else {
                s.setConfig("PreferredAuthentications", "password,keyboard-interactive")
                s.setPassword(hop.password)
                s.setUserInfo(PasswordInfo(hop.password))
            }
            if (hop.compression) {
                s.setConfig("compression.s2c", "zlib@openssh.com,zlib,none")
                s.setConfig("compression.c2s", "zlib@openssh.com,zlib,none")
            }
            s.setServerAliveInterval(aliveMs(hop, false))
            s.setServerAliveCountMax(3)
            if (closed) throw IllegalStateException("Cancelled")
            s.connect(timeoutMs)
            sessions += s
            LogBus.ok(profile, "Connected to ${hop.displayName} ($alias)")
            onHop(index + 1)
            if (index < chain.lastIndex) {
                val next = chain[index + 1]
                via = s.setPortForwardingL("127.0.0.1", 0, next.host, next.port)
            }
        }
    }

    override fun startForwards(): Map<String, ForwardStatus> =
        profile.forwards.filter { it.enabled }.associate { it.id to startOne(it) }

    override fun retryFailed(current: Map<String, ForwardStatus>): Map<String, ForwardStatus> =
        current.mapValues { (id, st) ->
            if (st.ok) st else profile.forwards.firstOrNull { it.id == id }?.let { startOne(it) } ?: st
        }

    private fun startOne(f: Forward): ForwardStatus = try {
        val target = sessions.last()
        when (f.type) {
            ForwardType.LOCAL -> {
                target.setPortForwardingL(f.bindHost, f.bindPort, f.targetHost, f.targetPort)
            }
            ForwardType.REMOTE -> {
                target.setPortForwardingR(f.bindHost, f.bindPort, f.targetHost, f.targetPort)
            }
            ForwardType.DYNAMIC -> {
                val srv = LocalSocksServer(f.bindHost, f.bindPort, profile) { target }
                srv.start()
                socksServers += srv
            }
            ForwardType.REMOTE_SOCKS -> {
                target.setPortForwardingR(
                    f.bindHost, f.bindPort, ReverseSocksDaemon::class.java.name, arrayOf<Any>(profile.id),
                )
            }
        }
        LogBus.ok(profile, "Forward ready: ${f.label()}")
        ForwardStatus(true, if (f.listensOnServer) "Listening on the server" else "Listening on this phone")
    } catch (e: Exception) {
        val msg = e.message ?: e.javaClass.simpleName
        LogBus.w(profile, "Forward failed: ${f.label()} · $msg")
        ForwardStatus(false, msg)
    }

    /** The session to the target server (the last hop), once connected. */
    val target: Session? get() = sessions.lastOrNull()?.takeIf { !closed }

    override fun vpnUpstream(): VpnUpstream? = target?.let { VpnUpstream.Ssh(it) }

    override fun isAlive(): Boolean = !closed && sessions.isNotEmpty() && sessions.all { it.isConnected }

    private var resting = false

    /** Each sign of life wakes a phone's radio. One that the user chose may be what a network needs, so it stays. */
    override fun rest(resting: Boolean) {
        if (closed || resting == this.resting) return
        this.resting = resting
        sessions.zip(chain).forEach { (s, hop) -> runCatching { s.setServerAliveInterval(aliveMs(hop, resting)) } }
    }

    private fun aliveMs(hop: Profile, resting: Boolean): Int =
        (if (resting && hop.keepAliveSec == KEEP_ALIVE_SEC) RESTING_ALIVE_SEC else hop.keepAliveSec.coerceIn(5, 300)) * 1000

    override fun close() {
        closed = true
        socksServers.forEach { runCatching { it.close() } }
        socksServers.clear()
        sessions.asReversed().forEach { runCatching { it.disconnect() } }
        sessions.clear()
    }

    private companion object {
        const val RESTING_ALIVE_SEC = 60
    }

    /** Answers each password prompt once. A rejected password is not sent again. */
    private class PasswordInfo(private val pw: String) : UserInfo, UIKeyboardInteractive {
        // The password is already set on the session, so the first try uses it; never prompt again.
        private var passwordAsked = true
        private var interactiveAsked = false
        override fun getPassphrase(): String? = null
        override fun getPassword(): String = pw
        override fun promptPassword(message: String?): Boolean {
            if (passwordAsked) return false
            passwordAsked = true
            return true
        }
        override fun promptPassphrase(message: String?): Boolean = false
        override fun promptYesNo(message: String?): Boolean = false
        override fun showMessage(message: String?) {}
        override fun promptKeyboardInteractive(
            destination: String?,
            name: String?,
            instruction: String?,
            prompt: Array<out String>?,
            echo: BooleanArray?,
        ): Array<String>? {
            if (interactiveAsked) return null
            interactiveAsked = true
            return Array(prompt?.size ?: 0) { pw }
        }
    }
}
