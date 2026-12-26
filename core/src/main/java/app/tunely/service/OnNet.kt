package app.tunely.service

import app.tunely.data.Net
import app.tunely.data.NetCopy
import app.tunely.data.NetPin
import app.tunely.data.Store

/** Finds the proxy of a connection for traffic that may only use one kind of network. */
object OnNet {
    /**
     * The proxy of the connection [id] whose own traffic uses [net] now, or 0 if there is none: neither
     * the choice made for the app nor the one made for the connection is ever broken for the other.
     */
    fun portOf(id: String, net: NetPin): Int {
        if (net == NetPin.ANY) return port(id)
        return when (Store.vault.value.netOf(id)) {
            net -> port(id)
            NetPin.ANY -> if (Net.current == net) port(id) else port(NetCopy.key(id, net))
            else -> 0
        }
    }

    private fun port(key: String): Int = TunnelHub.get(key)?.takeIf { it.phase != Phase.ERROR }?.proxyPort ?: 0
}
