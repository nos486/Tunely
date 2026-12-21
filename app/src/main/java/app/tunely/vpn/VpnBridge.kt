package app.tunely.vpn

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import app.tunely.data.LogBus
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.service.Notifier
import app.tunely.ssh.LocalSocksServer
import com.jcraft.jsch.Session
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class VpnState(
    /** The profile that holds the VPN, if any. Only one server can hold it at a time. */
    val ownerId: String? = null,
    /** True once Android has the VPN interface up. */
    val up: Boolean = false,
    /** Why the VPN is not up for a profile that asked for it, by profile id. */
    val problems: Map<String, String> = emptyMap(),
)

/** What the VPN sends apps' traffic into. */
sealed interface VpnUpstream {
    /** An SSH session: Tunely runs a private SOCKS5 server whose connections are SSH channels (TCP only). */
    data class Ssh(val session: Session) : VpnUpstream
    /** A SOCKS5 proxy already on 127.0.0.1, such as Xray's (TCP and UDP). Its port stays the same across reconnects. */
    data class Socks(val port: Int) : VpnUpstream
}

/**
 * Ties a connected tunnel to the Android VPN.
 *
 * Apps' traffic goes: VPN interface → hev-socks5-tunnel → a private SOCKS5 server on 127.0.0.1 →
 * a direct-tcpip channel of the current SSH session. The SOCKS server and the VPN stay up while the
 * tunnel reconnects; connections made in that gap fail instead of leaking outside the tunnel.
 * A V2Ray profile instead points the VPN straight at Xray's SOCKS port, which carries UDP too.
 */
object VpnBridge {
    private val _state = MutableStateFlow(VpnState())
    val state: StateFlow<VpnState> = _state

    private val main = Handler(Looper.getMainLooper())
    private var owner: String? = null
    @Volatile private var session: Session? = null
    private var socks: LocalSocksServer? = null
    /** The SOCKS port the VPN engine uses: [socks]'s, or Xray's. */
    private var socksPort = 0
    /** Profiles whose VPN the user or another VPN app turned off; not brought back until restarted. */
    private val revoked = mutableSetOf<String>()

    @Volatile var service: TunelyVpnService? = null

    /** The tunnel of [profile] is connected; send the VPN's traffic into [upstream]. */
    @Synchronized
    fun attach(ctx: Context, profile: Profile, upstream: VpnUpstream?) {
        if (upstream == null || profile.id in revoked) return
        val holder = owner
        if (holder != null && holder != profile.id) {
            problem(profile, "VPN is already used by ${Store.profile(holder)?.displayName ?: "another server"}")
            return
        }
        TProxy.loadError()?.let {
            problem(profile, "The VPN engine could not load on this phone (${it.javaClass.simpleName})")
            return
        }
        if (VpnService.prepare(ctx) != null) {
            problem(profile, "VPN permission not given. Open Tunely and connect this server to allow it")
            Notifier.alert(ctx, ("vpn" + profile.id).hashCode(), profile.displayName, "Tunely needs your OK to start the VPN. Open the app and connect the server again.")
            return
        }
        val port: Int
        when (upstream) {
            is VpnUpstream.Ssh -> {
                session = upstream.session
                if (holder == profile.id && socks != null) return
                val srv = LocalSocksServer("127.0.0.1", 0, profile) { session }
                try {
                    srv.start()
                } catch (e: Exception) {
                    session = null
                    problem(profile, "VPN could not start its local proxy: ${e.message}")
                    return
                }
                socks = srv
                port = srv.localPort
            }
            is VpnUpstream.Socks -> {
                if (holder == profile.id && socksPort == upstream.port) return
                if (holder == profile.id) dropOwner()
                port = upstream.port
            }
        }
        socksPort = port
        owner = profile.id
        _state.value = _state.value.copy(ownerId = profile.id, up = false, problems = _state.value.problems - profile.id)
        LogBus.i(profile, "Starting VPN")
        try {
            ctx.startService(
                Intent(ctx, TunelyVpnService::class.java)
                    .setAction(TunelyVpnService.ACTION_UP)
                    .putExtra(TunelyVpnService.EXTRA_PORT, port)
                    .putExtra(TunelyVpnService.EXTRA_NAME, profile.displayName),
            )
        } catch (e: Exception) {
            dropOwner()
            problem(profile, "VPN could not start: ${e.message}")
        }
    }

    /** The tunnel of [profileId] lost its session; keep the VPN up and wait for the next one. */
    @Synchronized
    fun detach(profileId: String) {
        if (owner == profileId) session = null
    }

    /** The user turned the tunnel off (or it gave up): take the VPN down. */
    @Synchronized
    fun release(profileId: String) {
        revoked -= profileId
        _state.value = _state.value.copy(problems = _state.value.problems - profileId)
        if (owner != profileId) return
        dropOwner()
        LogBus.i(Store.profile(profileId), "VPN stopped")
        main.post { service?.shutdown() }
    }

    /** The DNS route changed between the far end and the global DNS server: rebuild the VPN to switch. */
    fun reloadDns() {
        main.post { service?.reload() }
    }

    /** Is [port] still the SOCKS port of the current owner? Stale start requests are ignored. */
    @Synchronized
    fun wants(port: Int): Boolean = owner != null && socksPort == port

    @Synchronized
    fun onUp() {
        if (owner == null) return
        _state.value = _state.value.copy(up = true)
        LogBus.ok(Store.profile(owner), "VPN up: phone traffic now goes through the server")
    }

    /** Android could not create the interface, or the engine did not start. */
    @Synchronized
    fun onFailed(reason: String) {
        val id = owner ?: return
        dropOwner()
        problem(Store.profile(id), reason)
    }

    /** Android revoked the VPN: turned off in settings, or another VPN app started. The SSH tunnel stays. */
    @Synchronized
    fun onRevoked() {
        val id = owner ?: return
        revoked += id
        dropOwner()
        problem(Store.profile(id), "VPN was turned off by Android or another VPN app. The SSH tunnel stays up; reconnect the server to bring the VPN back")
    }

    private fun dropOwner() {
        owner = null
        session = null
        socks?.close()
        socks = null
        socksPort = 0
        _state.value = _state.value.copy(ownerId = null, up = false)
    }

    private fun problem(profile: Profile?, msg: String) {
        LogBus.w(profile, msg)
        if (profile != null) _state.value = _state.value.copy(problems = _state.value.problems + (profile.id to msg))
    }
}
