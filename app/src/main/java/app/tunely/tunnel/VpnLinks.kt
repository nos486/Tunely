package app.tunely.tunnel

import android.content.Context
import app.tunely.anyconnect.AnyConnectClient
import app.tunely.anyconnect.AnyConnectServer
import app.tunely.data.Kind
import app.tunely.data.LogBus
import app.tunely.data.Net
import app.tunely.data.Profile
import app.tunely.keyhan.KeyhanPrompt
import app.tunely.keyhan.KeyhanPrompts
import app.tunely.ikev2.Ike2Client
import app.tunely.l2tp.L2tpClient
import app.tunely.openvpn.OvpnClient
import app.tunely.openvpn.OvpnConfig
import app.tunely.sstp.SstpClient
import app.tunely.vpn.DnsResolver
import app.tunely.vpn.Socks5Client
import app.tunely.wireguard.WgClient
import app.tunely.wireguard.WgConfig
import java.util.Optional
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** This connection, showing the address in [config]. */
fun Profile.at(config: OvpnConfig): Profile = copy(host = config.host, port = config.port)

/** The connection of a WireGuard file. Throws [VpnConfigException] if it can't be used. */
fun wireGuardProfile(text: String, name: String = ""): Profile {
    val config = WgConfig.parse(text)
    return Profile(kind = Kind.WIREGUARD, name = name.trim().ifEmpty { config.host }.take(60), host = config.host, port = config.port, vpnConfig = text)
}

/**
 * A connection over one of the VPN protocols that carry IP packets, with its proxy on [socksPort].
 * With [viaSocksPort], it reaches its server through that proxy: the connection below it in the
 * chain, which carries no UDP if it is SSH. With [askWith], the server's questions, such as a
 * one-time code, are put to the user; without it they are an error.
 */
fun vpnLink(profile: Profile, socksPort: Int, viaSocksPort: Int = 0, viaSsh: Boolean = false, askWith: Context? = null): PacketLink =
    PacketLink(profile, socksPort) {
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
        val log: (String) -> Unit = { LogBus.i(profile, it) }
        when (profile.kind) {
            Kind.OPENVPN -> OvpnClient(
                OvpnConfig.parse(profile.vpnConfig), profile.username, profile.password, profile.passphrase, dialer, udpWorks = !viaSsh, log,
            )
            Kind.ANYCONNECT -> AnyConnectClient(
                server = AnyConnectServer(profile.host, profile.port, profile.serverPath.ifEmpty { "/" }),
                username = profile.username,
                password = profile.password,
                group = profile.group,
                pin = profile.serverPin,
                dialer = dialer,
                sessionKey = with(profile) { listOf(id, host, port, serverPath, group, username, password.hashCode()).joinToString("\n") },
                ask = askWith?.let { ctx -> { title, hint -> askUser(ctx, profile, title, hint) } },
                log = log,
            )
            Kind.L2TP -> L2tpClient(profile.host, profile.username, profile.password, profile.psk, dialer, udpWorks = !viaSsh, log)
            Kind.SSTP -> SstpClient(profile.host, profile.port, profile.username, profile.password, profile.serverPin, dialer, log)
            Kind.WIREGUARD -> WgClient(WgConfig.parse(profile.vpnConfig), dialer, udpWorks = !viaSsh, log)
            Kind.IKEV2 -> Ike2Client(
                profile.host, profile.username, profile.password, profile.psk, profile.serverId, profile.serverPin, dialer, udpWorks = !viaSsh, log,
            )
            else -> throw IllegalArgumentException("${profile.kind} has a link of its own")
        }
    }

private const val ANSWER_MINUTES = 5L

/** Shows a question over whatever screen is open and waits for the answer. Null if the user cancelled. */
private fun askUser(ctx: Context, profile: Profile, title: String, hint: String): String? {
    val answer = ArrayBlockingQueue<Optional<String>>(1)
    try {
        KeyhanPrompts.show(ctx, profile, KeyhanPrompt.Text(profile.id, title, hint) { answer.offer(Optional.ofNullable(it)) })
        val given = answer.poll(ANSWER_MINUTES, TimeUnit.MINUTES) ?: throw VpnConfigException("The server asked for \"$title\" and got no answer")
        return given.orElse(null)
    } finally {
        KeyhanPrompts.clear(profile.id)
    }
}
