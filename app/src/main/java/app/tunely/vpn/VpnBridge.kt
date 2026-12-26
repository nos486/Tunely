package app.tunely.vpn

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import app.tunely.data.AppRoutes
import app.tunely.data.LogBus
import app.tunely.data.Net
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.data.Wall
import app.tunely.service.Notifier
import app.tunely.ssh.LocalSocksServer
import com.jcraft.jsch.Session
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

data class VpnState(
    /** The profile that holds the VPN, if any. Only one server can hold it at a time. */
    val ownerId: String? = null,
    /** True once Android has the VPN interface up. */
    val up: Boolean = false,
    /** Why the VPN is not up for a profile that asked for it, by profile id. */
    val problems: Map<String, String> = emptyMap(),
    /** No connection has the VPN, but it is up: for the firewall, to stay up, or on the way to the next connection. */
    val walled: Boolean = false,
    /** Android or another VPN app took the VPN away, so that one is left alone until the user turns something on here. */
    val takenAway: Boolean = false,
    /** Android's "Block connections without VPN" is on for Tunely, so apps outside the VPN have no internet. */
    val lockdown: Boolean = false,
)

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

    private const val GONE_NS = 3_000_000_000L

    private val main = Handler(Looper.getMainLooper())
    private var owner: String? = null
    @Volatile private var session: Session? = null
    private var socks: LocalSocksServer? = null
    /** The SOCKS port the VPN engine uses: [socks]'s, or Xray's. */
    private var socksPort = 0
    /** Profiles whose VPN the user or another VPN app turned off; not brought back until restarted. */
    private val revoked = mutableSetOf<String>()

    /** Android gave the VPN to Tunely, and no other app took it since. */
    @Volatile private var ours = false
    /** When Tunely's own VPN ended, by [System.nanoTime]. Android still lists it for a moment, and it is nobody else's. */
    @Volatile private var goneAt = 0L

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
        ours = true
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
        _state.update { it.copy(ownerId = profile.id, up = false, problems = it.problems - profile.id) }
        LogBus.i(profile, "Starting VPN")
        try {
            ctx.startService(
                Intent(ctx, TunelyVpnService::class.java)
                    .setAction(TunelyVpnService.ACTION_SYNC),
            )
        } catch (e: Exception) {
            dropOwner()
            problem(profile, "VPN could not start: ${e.message}")
        }
    }

    /** What the firewall has to do by itself now, while no connection has the VPN. */
    fun walled(): Wall? = if (guards()) Store.vault.value.wall(Net.current) else null

    /** The VPN has something to do without a connection too, now or on another network. */
    fun guards(): Boolean = AppRouter.supported && !_state.value.takenAway && Store.vault.value.stays

    /** Android's VPN is to stay up, connection or not; see [app.tunely.data.Vault.keepVpn]. */
    fun keeps(): Boolean = guards() && Store.vault.value.keepVpn

    /** Names have to come to Tunely without a connection too; see [app.tunely.data.Vault.namesHere]. */
    fun names(): Boolean = guards() && Store.vault.value.namesHere

    /** Without a connection, everything passes through Tunely all the same: to stay up, or to be looked at. */
    fun carriesAll(): Boolean = keeps() || guards() && Store.vault.value.looksAtAll

    private fun needed(): Boolean = carriesAll() || names() || walled() != null

    /**
     * Raises, changes or drops the VPN that is there without a connection. True while there is something for
     * it to do, if not on this network then on another one, so somebody has to stay and notice.
     * [asked] is the user's own wish, for which another VPN app has to go.
     */
    fun syncWall(ctx: Context, asked: Boolean = false): Boolean {
        if (asked) _state.update { it.copy(takenAway = false) }
        if (!ours && needed()) {
            // To prepare is to take the VPN from the app that has it, if the user ever allowed Tunely to.
            if (!asked && othersVpn(ctx)) _state.update { it.copy(takenAway = true) }
            else if (VpnService.prepare(ctx) != null) {
                LogBus.w(null, "The firewall is not working: Tunely has no VPN permission")
                return false
            } else ours = true
        }
        if (!needed()) service?.sync()
        else try {
            ctx.startService(Intent(ctx, TunelyVpnService::class.java).setAction(TunelyVpnService.ACTION_SYNC))
        } catch (e: Exception) {
            LogBus.w(null, "The firewall could not start: ${e.message}")
            return false
        }
        return guards()
    }

    /** Whether another app may have the VPN: there is one that [service] knows nothing of. */
    @Suppress("DEPRECATION")
    fun othersVpn(ctx: Context): Boolean {
        if (ours || goneAt != 0L && System.nanoTime() - goneAt < GONE_NS) return false
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        return cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
    }

    /**
     * Keeps the socket [fd] outside whatever VPN or wall Tunely has up, so a connection Tunely makes
     * for itself (such as Keyhan signing in to its server) leaves over the real network instead of
     * being swallowed by the tunnel. False when there is no VPN of ours to protect it from, which is
     * harmless: then the socket already goes out directly.
     */
    fun protect(fd: Int): Boolean = fd > 0 && service?.protect(fd) == true

    /** True while Tunely has a VPN or wall of its own up, so a self-made socket may need [protect]. */
    val hasVpn: Boolean get() = service != null

    /** To be called before looking again whether the VPN can be had. */
    fun retryWall() = _state.update { it.copy(takenAway = false) }

    /** Nothing of ours is up, or Android refused it: the next one has to ask for the VPN again. */
    fun onGone() {
        if (ours) goneAt = System.nanoTime()
        ours = false
    }

    fun onWall(up: Boolean) {
        val before = _state.getAndUpdate { it.copy(walled = up) }.walled
        if (up && !before) LogBus.i(null, "The VPN is up without a connection")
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
        _state.update { it.copy(problems = it.problems - profileId) }
        if (owner != profileId) return
        dropOwner()
        LogBus.i(Store.profile(profileId), "VPN stopped")
        main.post { service?.sync() }
    }

    /** DNS, app or rule settings changed in a way the running VPN can't pick up: rebuild it. */
    fun reloadDns() {
        main.post { service?.sync(again = true) }
    }

    /** The SOCKS port of the connection that has the VPN, or 0 if none has. */
    @Synchronized
    fun port(): Int = if (owner != null) socksPort else 0

    @Synchronized
    fun onUp(lockdown: Boolean) {
        if (owner == null) return
        _state.update { it.copy(up = true, takenAway = false, lockdown = lockdown) }
        if (lockdown && AppRoutes.DIRECT in Store.vault.value.appRoutes.apps.values)
            LogBus.w(null, "Direct apps have no internet: Android's \"Block connections without VPN\" is on for Tunely")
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
        ours = false
        _state.update { it.copy(takenAway = true) }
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
        _state.update { it.copy(ownerId = null, up = false) }
    }

    private fun problem(profile: Profile?, msg: String) {
        LogBus.w(profile, msg)
        if (profile != null) _state.update { it.copy(problems = it.problems + (profile.id to msg)) }
    }
}
