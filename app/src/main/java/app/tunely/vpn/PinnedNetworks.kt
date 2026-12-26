package app.tunely.vpn

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import app.tunely.data.LogBus
import app.tunely.data.Net
import app.tunely.data.NetPin
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket

/**
 * Wi-Fi and mobile data side by side, each with a proxy that only leads out over it ([NetProxy]).
 *
 * Android switches mobile data off while there is Wi-Fi, unless an app asks for it, and keeping both on
 * costs battery. So it is asked for only while something needs it: a connection that runs on it ([hold]),
 * or an app's own traffic, from its first connection until shortly after its last.
 */
object PinnedNetworks {
    private const val IDLE_MS = 30_000L

    private val main = Handler(Looper.getMainLooper())
    private lateinit var cm: ConnectivityManager
    private val wifi = Slot(NetPin.WIFI, NetworkCapabilities.TRANSPORT_WIFI, patienceMs = 2_000)
    /** The modem needs some seconds to go online. */
    private val mobile = Slot(NetPin.MOBILE, NetworkCapabilities.TRANSPORT_CELLULAR, patienceMs = 10_000)

    /** Told when a network comes, goes or is replaced by another of its kind. */
    @Volatile var onChange: (NetPin) -> Unit = {}

    fun init(ctx: Context) {
        cm = ctx.getSystemService(ConnectivityManager::class.java)
        Net.pinned = { net -> slot(net)?.port() ?: -1 }
    }

    private fun slot(net: NetPin): Slot? = when (net) {
        NetPin.ANY -> null
        NetPin.WIFI -> wifi
        NetPin.MOBILE -> mobile
    }

    /** Keeps just these networks on from now on, as far as the phone has them. */
    fun hold(nets: Set<NetPin>) = listOf(wifi, mobile).forEach { it.hold(it.net in nets) }

    /** What to say while [net] is not there, or null if it is. Only right for one that is on [hold]. */
    fun missing(net: NetPin): String? = slot(net)?.takeIf { it.network == null }?.let { "Waiting for ${label(net)}" }

    fun label(net: NetPin): String = when (net) {
        NetPin.ANY -> "the internet"
        NetPin.WIFI -> "Wi-Fi"
        NetPin.MOBILE -> "mobile data"
    }

    /** The kind of a network, or [NetPin.ANY] if it is neither. */
    fun kindOf(caps: NetworkCapabilities): NetPin = when {
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetPin.WIFI
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetPin.MOBILE
        else -> NetPin.ANY
    }

    /** Ties a socket that a library made to [net]. Throws if that can't be done. */
    fun bind(fd: Int, net: NetPin) {
        val slot = slot(net) ?: return
        val network = slot.network ?: throw IOException("No ${label(net)} now")
        // A second handle of the same socket, so that closing it leaves the library's alone.
        ParcelFileDescriptor.fromFd(fd).use { network.bindSocket(it.fileDescriptor) }
    }

    private class Slot(val net: NetPin, private val transport: Int, private val patienceMs: Long) : NetExit {
        /** All of this kind that are up. The newest is used. */
        private val up = LinkedHashSet<Network>()
        @Volatile var network: Network? = null
            private set
        private var held = false
        private var users = 0
        private var callback: ConnectivityManager.NetworkCallback? = null
        private var askedAt = 0L
        private var proxy: NetProxy? = null
        private val lock = Object()
        private val idle = Runnable { synchronized(lock) { letGo() } }

        fun port(): Int = synchronized(lock) { (proxy ?: NetProxy(this).start().also { proxy = it }).port }

        fun hold(on: Boolean): Unit = synchronized(lock) {
            if (on == held) return
            held = on
            if (on) ask() else letGo()
        }

        // ACCESS_NETWORK_STATE and CHANGE_NETWORK_STATE are in the manifest.
        @SuppressLint("MissingPermission")
        private fun ask() {
            if (callback != null) return
            val request = NetworkRequest.Builder().addTransportType(transport).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(n: Network) = changed(this) { up -= n; up += n }
                override fun onLost(n: Network) = changed(this) { up -= n }
            }
            try {
                // Wi-Fi stays on by itself. Looking on is enough, and doesn't switch anything on.
                if (net == NetPin.WIFI) cm.registerNetworkCallback(request, cb) else cm.requestNetwork(request, cb)
                callback = cb
                askedAt = System.nanoTime()
            } catch (e: RuntimeException) {
                LogBus.w(null, "Android did not give ${label(net)}: ${e.message ?: e.javaClass.simpleName}")
            }
        }

        private fun changed(by: ConnectivityManager.NetworkCallback, change: () -> Unit) {
            val old: Network?
            synchronized(lock) {
                if (callback !== by) return
                old = network
                change()
                network = up.lastOrNull()
                lock.notifyAll()
                if (network == old) return
            }
            if (old != null) proxy?.drop()
            onChange(net)
        }

        private fun letGo() {
            if (held || users > 0) return
            callback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
            callback = null
            up.clear()
            network = null
        }

        override fun acquire(): Unit = synchronized(lock) {
            users++
            main.removeCallbacks(idle)
            ask()
            while (network == null) {
                val left = patienceMs - (System.nanoTime() - askedAt) / 1_000_000
                if (callback == null || left <= 0) {
                    release()
                    throw IOException("No ${label(net)} now")
                }
                lock.wait(left)
            }
        }

        override fun release(): Unit = synchronized(lock) {
            users--
            if (users == 0 && !held) {
                main.removeCallbacks(idle)
                main.postDelayed(idle, IDLE_MS)
            }
        }

        private fun now(): Network = network ?: throw IOException("No ${label(net)} now")
        override fun bind(socket: Socket) = now().bindSocket(socket)
        override fun bind(socket: DatagramSocket) = now().bindSocket(socket)
        override fun lookup(host: String): Array<InetAddress> = now().getAllByName(host)
    }
}
