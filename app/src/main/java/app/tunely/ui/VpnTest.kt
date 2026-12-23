package app.tunely.ui

import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.service.Phase
import app.tunely.service.TunnelHub
import app.tunely.service.TunnelRunner
import app.tunely.tunnel.UntrustedServerException
import app.tunely.tunnel.vpnLink
import app.tunely.xray.freePort

/** What the "Test connection" button of a VPN protocol found. */
class VpnTestResult(
    val text: String,
    /** The server is there, but nobody vouches for it: the user decides. */
    val untrusted: UntrustedServerException? = null,
)

/**
 * One-off: sign in, then close. If the chain is running and open (its last connection is a proxy),
 * the test goes through it, like starting this connection would. Blocks.
 */
fun testVpn(p: Profile): VpnTestResult {
    if (TunnelHub.get(p.id)?.phase == Phase.CONNECTED) {
        return VpnTestResult("This connection is running now. Many servers allow one sign-in at a time, so stop it first to test it.")
    }
    val top = Store.chain.lastOrNull()?.takeIf { !it.vpn && it.id != p.id }
    val below = Store.profile(top?.id)
    val viaPort = top?.let { TunnelHub.get(it.id)?.proxyPort } ?: 0
    val link = vpnLink(p, freePort(), viaPort, viaSsh = viaPort > 0 && below?.isSsh == true, ask = true)
    val start = System.currentTimeMillis()
    return try {
        link.connect()
        val route = if (viaPort > 0) " through ${below?.displayName}" else ""
        VpnTestResult("✓ Signed in after ${System.currentTimeMillis() - start} ms$route.")
    } catch (e: Throwable) {
        VpnTestResult("✗ ${TunnelRunner.friendly(e)}", e as? UntrustedServerException)
    } finally {
        link.close()
    }
}
