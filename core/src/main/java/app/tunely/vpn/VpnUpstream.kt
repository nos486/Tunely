package app.tunely.vpn

import com.jcraft.jsch.Session

/** What the VPN sends apps' traffic into. */
sealed interface VpnUpstream {
    /** An SSH session: Tunely runs a private SOCKS5 server whose connections are SSH channels (TCP only). */
    data class Ssh(val session: Session) : VpnUpstream
    /** A SOCKS5 proxy already on 127.0.0.1, such as Xray's (TCP and UDP). Its port stays the same across reconnects. */
    data class Socks(val port: Int) : VpnUpstream
}
