package app.tunely.data

import kotlinx.serialization.Serializable
import java.util.UUID

fun newId(): String = UUID.randomUUID().toString().replace("-", "").take(10)

@Serializable
enum class AuthType { PASSWORD, KEY }

/** What a saved connection is: an SSH server, or a V2Ray/Xray config from a share link. */
@Serializable
enum class Kind { SSH, XRAY }

/**
 * REMOTE       -R  a port on the server reaches a host:port seen from the phone
 * LOCAL        -L  a port on the phone reaches a host:port seen from the server
 * DYNAMIC      -D  a SOCKS5 proxy on the phone whose traffic exits from the server
 * REMOTE_SOCKS -R  a SOCKS5 proxy on the server whose traffic exits from the phone
 */
@Serializable
enum class ForwardType { REMOTE, LOCAL, REMOTE_SOCKS, DYNAMIC }

@Serializable
data class Forward(
    val id: String = newId(),
    val type: ForwardType = ForwardType.REMOTE,
    val bindHost: String = "0.0.0.0",
    val bindPort: Int = 8080,
    val targetHost: String = "127.0.0.1",
    val targetPort: Int = 8080,
    val enabled: Boolean = true,
) {
    val listensOnServer: Boolean
        get() = type == ForwardType.REMOTE || type == ForwardType.REMOTE_SOCKS

    val hasTarget: Boolean
        get() = type == ForwardType.REMOTE || type == ForwardType.LOCAL

    fun label(): String = when (type) {
        ForwardType.REMOTE -> "R $bindHost:$bindPort → $targetHost:$targetPort"
        ForwardType.LOCAL -> "L $bindHost:$bindPort → $targetHost:$targetPort"
        ForwardType.DYNAMIC -> "SOCKS phone $bindHost:$bindPort"
        ForwardType.REMOTE_SOCKS -> "SOCKS server $bindHost:$bindPort"
    }

    fun chip(): String = when (type) {
        ForwardType.REMOTE -> "R :$bindPort → $targetHost:$targetPort"
        ForwardType.LOCAL -> "L :$bindPort → $targetHost:$targetPort"
        ForwardType.DYNAMIC -> "SOCKS phone :$bindPort"
        ForwardType.REMOTE_SOCKS -> "SOCKS srv :$bindPort"
    }

    fun explain(server: String): String = when (type) {
        ForwardType.REMOTE ->
            "Port $bindPort on the server ($server) stays open and reaches $targetHost:$targetPort from this phone."
        ForwardType.LOCAL ->
            "Port $bindPort on this phone reaches $targetHost:$targetPort as the server sees it."
        ForwardType.DYNAMIC ->
            "Apps on this phone can use the SOCKS5 proxy $bindHost:$bindPort. Traffic leaves from the server."
        ForwardType.REMOTE_SOCKS ->
            "The server gets a SOCKS5 proxy on $bindHost:$bindPort. Traffic leaves from this phone's network."
    }
}

@Serializable
data class Profile(
    val id: String = newId(),
    val kind: Kind = Kind.SSH,
    val name: String = "",
    val host: String = "",
    val port: Int = 22,
    val username: String = "",
    val authType: AuthType = AuthType.PASSWORD,
    val password: String = "",
    val privateKey: String = "",
    val passphrase: String = "",
    val keyLabel: String = "",
    /** Saved profiles used as jump hosts, in order (like ssh -J a,b). */
    val jumpIds: List<String> = emptyList(),
    val forwards: List<Forward> = emptyList(),
    val autoStart: Boolean = true,
    val keepAliveSec: Int = 15,
    val compression: Boolean = false,
    /** Also bring up an Android VPN while connected, so every app's traffic leaves from the server. */
    val vpn: Boolean = false,
    /** True while the user wants this tunnel up. */
    val active: Boolean = false,
    /**
     * XRAY: another saved connection to go through first, or null to connect directly.
     * An SSH server (V2Ray over SSH) or another V2Ray connection (V2Ray over V2Ray).
     */
    val viaId: String? = null,
    /** XRAY: the share link (vless://, vmess://, trojan://, ss://). host and port are copied from it. */
    val xrayLink: String = "",
) {
    val isXray: Boolean get() = kind == Kind.XRAY

    val address: String
        get() = if (isXray) "${xrayLink.substringBefore("://").uppercase()} · $host:$port" else "$username@$host:$port"
    val displayName: String get() = name.ifBlank { host }
}

@Serializable
data class Vault(
    val profiles: List<Profile> = emptyList(),
    /** "host:port|key-type" -> base64 host key blob */
    val knownHosts: Map<String, String> = emptyMap(),
)
