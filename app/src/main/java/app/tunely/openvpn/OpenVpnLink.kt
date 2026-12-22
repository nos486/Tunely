package app.tunely.openvpn

import app.tunely.data.LogBus
import app.tunely.data.Net
import app.tunely.data.Profile
import app.tunely.tunnel.Dialer
import app.tunely.tunnel.PacketLink
import app.tunely.vpn.DnsResolver
import app.tunely.vpn.Socks5Client

/** This connection, showing the address in [config]. */
fun Profile.at(config: OvpnConfig): Profile = copy(host = config.host, port = config.port)

/**
 * An OpenVPN connection with its proxy on [socksPort]. With [viaSocksPort], it reaches its server
 * through that proxy: the connection below it in the chain, which carries no UDP if it is SSH.
 */
fun openVpnLink(profile: Profile, socksPort: Int, viaSocksPort: Int = 0, viaSsh: Boolean = false): PacketLink =
    PacketLink(profile, socksPort) {
        val config = OvpnConfig.parse(profile.vpnConfig)
        val dialer = Dialer(viaSocksPort, Net::resolve) { host ->
            // An SSH server would look the name up with its own DNS, which may lie. See TunnelRunner.
            if (!viaSsh || Socks5Client.isIpLiteral(host)) host
            else try {
                DnsResolver.lookupThrough(host, viaSocksPort).first
            } catch (e: Exception) {
                LogBus.w(profile, "Could not look up $host (${e.message}). Leaving it to the SSH server's DNS")
                host
            }
        }
        OvpnClient(config, profile.username, profile.password, profile.passphrase, dialer, udpWorks = !viaSsh) { LogBus.i(profile, it) }
    }
