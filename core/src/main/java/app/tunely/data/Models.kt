package app.tunely.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.util.UUID

fun newId(): String = UUID.randomUUID().toString().replace("-", "").take(10)

@Serializable
enum class AuthType { PASSWORD, KEY }

/** What a saved connection is: an SSH server, a V2Ray/Xray config from a share link, a Keyhan VPN licence, an OpenVPN or WireGuard file, or a server for Cisco AnyConnect (ocserv too), L2TP, SSTP or IKEv2. */
@Serializable
enum class Kind { SSH, XRAY, KEYHAN, OPENVPN, ANYCONNECT, L2TP, SSTP, WIREGUARD, IKEV2 }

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

/** Which of the phone's networks may be used: whatever there is, or only one kind and nothing without it. Android only. */
@Serializable
enum class NetPin { ANY, WIFI, MOBILE }

/** What the firewall does about an app that was just installed. */
@Serializable
enum class OnNewApp { NOTHING, ASK, BLOCK }

/** How often an SSH connection says that it is there, unless the user chose something else. */
const val KEEP_ALIVE_SEC = 15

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
    val keepAliveSec: Int = KEEP_ALIVE_SEC,
    val compression: Boolean = false,
    /** The mode last used to start this connection (true: VPN, false: proxy). Only a default for the UI. */
    val vpn: Boolean = false,
    /** True while this connection is one of [Vault.running]. */
    val active: Boolean = false,
    /** Port of this connection's SOCKS5 proxy on 127.0.0.1 while it runs; 0 picks a free one. */
    val proxyPort: Int = 0,
    /** XRAY: the share link (vless://, vmess://, trojan://, ss://). host and port are copied from it. */
    val xrayLink: String = "",
    /** DNS while this connection holds the VPN; null uses the global DNS server settings. */
    val dns: DnsSettings? = null,
    /** XRAY: the [Subscription] this server was picked from, or empty if it was added by hand. */
    val subId: String = "",
    /** KEYHAN: what was read from the licence file. Its password is [password]. */
    val keyhan: KeyhanLogin? = null,
    /**
     * OPENVPN: the .ovpn file, with the files it names inside it. host and port are copied from it. The
     * login is [username] and [password], and [passphrase] opens its private key.
     * WIREGUARD: the .conf file. host and port are copied from it.
     */
    val vpnConfig: String = "",
    /** ANYCONNECT: what follows the host in the server's address, such as "/?secret". */
    val serverPath: String = "",
    /** ANYCONNECT: the group to sign in to, or empty for the one the server suggests. */
    val group: String = "",
    /** ANYCONNECT, SSTP, IKEV2: SHA-256 of a certificate the user accepted, though no known authority vouches for it. */
    val serverPin: String = "",
    /** L2TP: the IPsec pre-shared key, or empty for L2TP without encryption. IKEV2: the key, or empty to sign in with the password. */
    val psk: String = "",
    /** IKEV2: the name the server goes by (its ID), or empty to accept the one it gives. */
    val serverId: String = "",
    /** The network this connects over. Only counts where it connects directly: on top of another connection, that one's does. */
    val net: NetPin = NetPin.ANY,
) {
    /** Whether it can run a second time without the server ending the first: see [Vault.copies]. */
    val canRunTwice: Boolean get() = isSsh || isXray

    val isSsh: Boolean get() = kind == Kind.SSH
    val isXray: Boolean get() = kind == Kind.XRAY
    val isKeyhan: Boolean get() = kind == Kind.KEYHAN
    val isOpenVpn: Boolean get() = kind == Kind.OPENVPN

    /** Whether this is one of the protocols made by [app.tunely.tunnel.vpnLink]. */
    val isPacketVpn: Boolean get() = kind in listOf(Kind.OPENVPN, Kind.ANYCONNECT, Kind.L2TP, Kind.SSTP, Kind.WIREGUARD, Kind.IKEV2)

    val address: String
        get() = when (kind) {
            Kind.SSH -> "$username@$host:$port"
            Kind.XRAY -> "${xrayLink.substringBefore("://").uppercase()} · $host:$port"
            Kind.KEYHAN -> keyhan?.fileName.orEmpty()
            Kind.OPENVPN -> "OpenVPN · $host:$port"
            Kind.ANYCONNECT -> "AnyConnect · $host:$port"
            Kind.L2TP -> (if (psk.isEmpty()) "L2TP" else "L2TP/IPsec") + " · $host"
            Kind.SSTP -> "SSTP · $host:$port"
            Kind.WIREGUARD -> "WireGuard · $host:$port"
            Kind.IKEV2 -> "IKEv2 · $host"
        }
    val displayName: String get() = name.ifBlank { if (isKeyhan) "Keyhan VPN" else host }

    /** Changes when the connection leads to another server, so its last known [ExitIp] no longer holds. */
    val exitKey: String
        get() = when (kind) {
            Kind.SSH, Kind.OPENVPN, Kind.L2TP, Kind.SSTP, Kind.WIREGUARD, Kind.IKEV2 -> "$host:$port"
            Kind.ANYCONNECT -> "$host:$port$serverPath $group"
            Kind.XRAY -> xrayLink.substringBefore('#')
            Kind.KEYHAN -> keyhan?.params.orEmpty()
        }
}

@Serializable
data class KeyhanServer(
    val address: String,
    val id: Long,
    val name: String = "",
    /** Whether sign-in tries this server. Off servers stay in the list but are skipped. */
    val enabled: Boolean = true,
)

/** A Keyhan licence, as read from its file. A personal credential: never exported or shared. */
@Serializable
data class KeyhanLogin(
    val fileName: String = "",
    /** The file's format, as Keyhan's library numbers them. */
    val module: Int = 0,
    /** The part of the file the library signs in with, base64. */
    val params: String = "",
    val userId: Long = 0,
    val servers: List<KeyhanServer> = emptyList(),
    /** Try [servers] in random order. */
    val random: Boolean = false,
    val clientPort: Int = 999,
    /** This phone's address in the tunnel, given by the server on the last connection. */
    val localIp: String = "",
    /** DNS servers for the tunnel set by the user; empty uses the server's. */
    val dnsServers: List<String> = emptyList(),
    /** Tells the server one device from another. Random, made once per saved licence. */
    val machineId: Long = UUID.randomUUID().let { it.mostSignificantBits xor it.leastSignificantBits },
    /** The client version reported to the server, as major.minor.patch.build. */
    val clientVersion: String = DEFAULT_VERSION,
    /**
     * The user id and client port the licence file itself gives. Kept apart from [userId] and
     * [clientPort] so Advanced settings can put them back after they are overridden; they default to
     * the file's values at import and stay put through later edits, so "Default" restores the file's.
     */
    val fileUserId: Long = userId,
    val fileClientPort: Int = clientPort,
    /** The server last signed in to, so the screen can show which one connected. 0 when none yet. */
    val lastServerId: Long = 0,
    val lastServerAddress: String = "",
) {
    /** [clientVersion] as the four numbers the library wants, falling back to the default if it is malformed. */
    fun versionParts(): IntArray {
        val parts = clientVersion.split('.').map { it.trim().toIntOrNull() }
        return if (parts.size == 4 && parts.all { it != null && it >= 0 }) {
            IntArray(4) { parts[it]!! }
        } else {
            DEFAULT_VERSION.split('.').map { it.toInt() }.toIntArray()
        }
    }

    companion object {
        const val DEFAULT_VERSION = "6.11.1.44903"
    }
}

/**
 * One running connection in the chain. Connections are stacked in the order they were started:
 * each one connects through the one before it (its SOCKS5 proxy), and the first one connects
 * directly. A connection started as VPN carries the phone's traffic and closes the chain.
 */
@Serializable
data class ChainEntry(
    val id: String,
    val vpn: Boolean = false,
)

/** A connection that runs as a proxy of its own, next to the chain: directly, or through the running one [via]. */
@Serializable
data class ProxyEntry(
    val id: String,
    val via: String = "",
)

@Serializable
data class Vault(
    val profiles: List<Profile> = emptyList(),
    /** The running chain, first (direct) to last. Only the last entry can be a VPN. */
    val chain: List<ChainEntry> = emptyList(),
    /** The chain as it was before "Stop all", so the Quick Settings tile can bring it back. */
    val lastChain: List<ChainEntry> = emptyList(),
    /**
     * On the Mac, connections run next to each other, and [chain] is only the way of the one that has
     * the Mac's traffic. These are all the others, each after the one it goes through. Empty on Android.
     */
    val proxies: List<ProxyEntry> = emptyList(),
    /** The same for [proxies] as [lastChain] is for [chain]. */
    val lastProxies: List<ProxyEntry> = emptyList(),
    /** "host:port|key-type" -> base64 host key blob */
    val knownHosts: Map<String, String> = emptyMap(),
    /** The global DNS server used while a connection runs as VPN. */
    val dns: DnsSettings = DnsSettings(),
    /** Use IPv6 at all. Off: IPv4 only everywhere (see [Net]). */
    val ipv6: Boolean = false,
    /** "Iran goes direct", from before there were rules. Only counts while [siteRules] is null. */
    val bypassIran: Boolean = true,
    /**
     * Where sites go while the VPN is on: a key of [SiteRules] → a connection's id, [AppRoutes.DIRECT]
     * or [SiteRules.VPN]. Null until the user changes a rule; read [rules] instead.
     */
    val siteRules: Map<String, String>? = null,
    /** Rules for addresses and sites that the user typed in. They come before [rules]. */
    val ownRules: List<OwnRule> = emptyList(),
    /** What no rule is about goes direct, so only what a rule sends into the VPN uses it. */
    val restDirect: Boolean = false,
    /** While the VPN is on, local networks (10.x, 172.16-31.x, 192.168.x, link-local, multicast) stay out of it. */
    val bypassLan: Boolean = true,
    /** V2Ray subscription links. Only the servers picked from them are on the home screen. */
    val subscriptions: List<Subscription> = emptyList(),
    /** Connection id -> the address it was last seen coming out of (home screen, "Check IP"). */
    val exitIps: Map<String, ExitIp> = emptyMap(),
    /** Apps with a connection of their own while the VPN is on. Empty: every app uses the VPN's connection. */
    val appRoutes: AppRoutes = AppRoutes(),
    /** Connections the user stopped that would otherwise run for the apps given to them. */
    val paused: Set<String> = emptySet(),
    /** Iranian apps the user was asked about ("send them direct?"), whatever the answer, so as not to ask again. */
    val directAsked: Set<String> = emptySet(),
    /**
     * The routing profiles, once there is more than one or the first got a name. What the one in use
     * ([routeProfile]) says is in [appRoutes], [siteRules], [ownRules] and [restDirect]; its place in here
     * has what it was when it came into use. Read [routeProfiles] instead.
     */
    val savedRoutes: List<RouteProfile> = emptyList(),
    /** The id of the routing profile in use. */
    val routeProfile: String = RouteProfile.FIRST,
    /** Keyhan's section is in use (Settings). Off: it is hidden and never runs. See [withKeyhan]. */
    val keyhanOn: Boolean = false,
    /** Android: whether Tunely is on, as last chosen. Null until it was; read [on] instead. */
    val power: Boolean? = null,
    /**
     * Android: its VPN stays up for as long as Tunely is on, whether or not a connection has it. Without one,
     * Tunely sends everything on directly, and on the way to one, nothing goes out.
     */
    val keepVpn: Boolean = false,
    /** Android: the ad blocker, see [app.tunely.geo.AdBlock]. */
    val ads: AdSettings = AdSettings(),
    /** Android: apps whose requests the user looks at. They are in the VPN for that, the direct ones too. */
    val watched: Set<String> = emptySet(),
    /** Android: the requests of all apps are recorded. Those that go direct stay out, unless they are [watched]. */
    val watchAll: Boolean = false,
    /** Android: with [watchAll], those that go direct are in the VPN too, and only pass through it. */
    val watchDirect: Boolean = false,
    /** Android: about apps that are installed while Tunely is on. */
    val onNewApp: OnNewApp = OnNewApp.ASK,
) {
    /**
     * Tunely is on: its firewall holds ([AppRoutes.blocked] and [AppRoutes.kept]), whether or not a
     * connection has the VPN. To connect turns it on, but to disconnect leaves it on.
     */
    val on: Boolean get() = power ?: (chain.isNotEmpty() || appRoutes.keepBlocked)

    /** The firewall has something to do, now or once the phone is on another network. */
    val guards: Boolean get() = on && appRoutes.guards

    /** Something has to be there while Tunely is on, without a connection too. */
    val stays: Boolean get() = guards || on && (keepVpn || looks || onNewApp == OnNewApp.BLOCK) || namesHere

    /** Names that apps look up have to come to Tunely while it is on, without a connection too. */
    val namesHere: Boolean get() = on && (ads.on || dns.alone)

    /** See [AppRoutes.wall]. */
    fun wall(current: NetPin): Wall? = if (on) appRoutes.wall(current, looked) else null

    /** By app, or [AppRoutes.EVERY]: the filters that say something now. Where traffic goes is only settled while the VPN is on. */
    private val filtering: Map<String, List<Filter>>
        get() {
            if (appRoutes.filters.isEmpty()) return emptyMap()
            val vpn = chain.lastOrNull()?.vpn == true
            return appRoutes.filters.mapValues { (_, list) -> list.filter { it.on && (it.target == AppRoutes.BLOCK || vpn && it.routes) } }.filterValues { it.isNotEmpty() }
        }

    /** The apps whose traffic has to pass through Tunely one by one: to show it, or to keep it from some places. */
    val looked: Set<String>
        get() = watched + filtering.keys.filter { it != AppRoutes.EVERY && (appRoutes.apps[it] ?: appRoutes.others) != AppRoutes.BLOCK } +
            (if (watchAll && watchDirect) appRoutes.appsOf(AppRoutes.DIRECT) else emptyList()) - AppRoutes.ALWAYS_OUTSIDE

    /** The same for all apps that don't go direct. */
    val looksAtAll: Boolean get() = watchAll || AppRoutes.EVERY in filtering

    /** Apps that nothing was chosen for are in the VPN to be looked at, though they go direct. */
    val takesOthersIn: Boolean get() = watchAll && watchDirect && appRoutes.onlyListed

    val looks: Boolean get() = looksAtAll || looked.isNotEmpty()

    /** Whether the requests of [app] are noted. */
    fun records(app: String): Boolean = looksAtAll || app in looked

    /** The rules that hold: the user's, or Iran direct (unless it was turned off before there were rules). */
    val rules: Map<String, String> get() = siteRules ?: if (bypassIran) SiteRules.DEFAULT else emptyMap()

    /** Those of the [iranian] apps to suggest sending direct: nothing is chosen for them, and the user wasn't asked yet. */
    fun directToSuggest(iranian: Set<String>): Set<String> =
        if (appRoutes.onlyListed || appRoutes.othersBlocked) emptySet() else iranian - appRoutes.apps.keys - directAsked

    /** The connections chosen for at least one rule. */
    val ruleConnections: List<String> get() = connectionsIn(siteTargets + appRoutes.filterTargets())

    private val siteTargets: List<String> get() = ownRules.filter { it.on }.map { it.target } + rules.values

    private fun connectionsIn(targets: Collection<String>): List<String> = targets.filter { it != AppRoutes.DIRECT && it != AppRoutes.BLOCK && it != SiteRules.VPN }.distinct()

    /** Something decides where traffic goes, so all of it has to be looked at. */
    val hasRules: Boolean get() = rules.isNotEmpty() || ownRules.any { it.on } || restDirect

    /** All that [hasRules] is about, to notice a change in it. */
    val routing: List<Any> get() = listOf(rules, ownRules, restDirect)

    /**
     * Private addresses have to go into the VPN, instead of staying on the local network, because some
     * of them belong to a company behind one of the connections.
     */
    val privateInVpn: Boolean
        get() = keyhanInVpn || ownRules.any { r ->
            r.on && r.target != AppRoutes.DIRECT && (r.target == SiteRules.VPN || r.target == AppRoutes.BLOCK || shownProfiles.any { it.id == r.target }) && r.sites.any(SiteText::isPrivate)
        } || appRoutes.filtersPrivate

    /** Inside the VPN, each app has to be told apart: some go another way than the rest. */
    val splitsApps: Boolean get() = appRoutes.splits || restDirect && SiteRules.VPN in appRoutes.apps.values

    /** Every routing profile as it is now. There is always one, and [routeProfile] is one of them. */
    val routeProfiles: List<RouteProfile>
        get() = savedRoutes.map { if (it.id == routeProfile) it.filledFrom(this) else it }
            .ifEmpty { listOf(RouteProfile(routeProfile, RouteProfile.FIRST_NAME).filledFrom(this)) }

    /** The one in use. */
    val currentRoutes: RouteProfile get() = routeProfiles.let { all -> all.firstOrNull { it.id == routeProfile } ?: all.first() }

    /** With the routing profile [id] in use. The one before it keeps what was changed in it. */
    fun withRoutes(id: String): Vault {
        val all = routeProfiles
        val next = all.firstOrNull { it.id == id } ?: return this
        return if (id == routeProfile) this else copy(savedRoutes = all).filledFrom(next)
    }

    /** With [profile] added, and in use. */
    fun withNewRoutes(profile: RouteProfile): Vault = copy(savedRoutes = routeProfiles + profile).filledFrom(profile)

    fun withRoutesNamed(id: String, name: String): Vault =
        copy(savedRoutes = routeProfiles.map { if (it.id == id) it.copy(name = name) else it })

    /** Without the routing profile [id]. If it was in use, the first of the others is now. The last one stays. */
    fun withoutRoutes(id: String): Vault {
        val left = routeProfiles.filter { it.id != id }
        if (left.isEmpty()) return this
        return copy(savedRoutes = left).let { if (id == routeProfile) it.filledFrom(left.first()) else it }
    }

    private fun filledFrom(p: RouteProfile): Vault =
        copy(routeProfile = p.id, appRoutes = p.appRoutes, siteRules = p.siteRules, ownRules = p.ownRules, restDirect = p.restDirect)

    /** See [Store.effectiveDns]. */
    val effectiveDns: DnsSettings
        get() = chain.lastOrNull()?.takeIf { it.vpn }?.let { e -> profiles.firstOrNull { it.id == e.id }?.dns } ?: dns

    /** With [rule] added, or in the place of the one it was made from. */
    fun withOwnRule(rule: OwnRule): Vault =
        copy(ownRules = if (ownRules.any { it.id == rule.id }) ownRules.map { if (it.id == rule.id) rule else it } else ownRules + rule)

    /** [key]'s traffic goes to [target] from now on; null removes the rule. */
    fun withRule(key: String, target: String?): Vault = copy(siteRules = if (target == null) rules - key else rules + (key to target))

    /**
     * What "Connect" starts: the chain as it runs or last ran, or before there was one, the first
     * connection as the VPN.
     */
    val plan: List<ChainEntry>
        get() = chain.ifEmpty { lastChain }.ifEmpty { listOfNotNull(shownProfiles.firstOrNull { !it.isKeyhan }?.let { ChainEntry(it.id, vpn = true) }) }

    /** [plan] with [id] at its end, in the place and the mode of the one that is there now. */
    fun planWith(id: String): List<ChainEntry> =
        plan.dropLast(1).filter { it.id != id }.map { it.copy(vpn = false) } + ChainEntry(id, vpn = plan.lastOrNull()?.vpn ?: true)

    /** [entries] without what can't run: what is not there any more, comes twice, or comes after a VPN. */
    fun runnable(entries: List<ChainEntry>): List<ChainEntry> {
        val shown = shownProfiles.mapTo(HashSet()) { it.id }
        val known = entries.filter { it.id in shown }.distinctBy { it.id }
        return known.mapIndexed { i, e -> if (i < known.lastIndex) e.copy(vpn = false) else e }
    }

    /**
     * Where the traffic of [app] goes while the VPN is on: a connection's id, [AppRoutes.DIRECT],
     * [AppRoutes.BLOCK], or [SiteRules.VPN] for the VPN's own connection. Rules can send single sites elsewhere.
     */
    fun wayOfApp(app: String): String {
        val own = appRoutes.apps[app]
        return when {
            app in AppRoutes.ALWAYS_OUTSIDE -> AppRoutes.DIRECT
            own != null -> own
            appRoutes.othersBlocked -> AppRoutes.BLOCK
            appRoutes.onlyListed || restDirect || isNearbyApp(app) -> AppRoutes.DIRECT
            else -> SiteRules.VPN
        }
    }

    /** All other apps use the VPN, but without a choice of its own [app] stays off it, to reach devices nearby. */
    fun isNearbyApp(app: String): Boolean = bypassLan && app in LocalWifiApps.packages &&
        !appRoutes.othersBlocked && !appRoutes.onlyListed && !restDirect

    /** An app without a choice of its own uses the VPN, so what can be chosen is which ones don't. */
    val allUseVpn: Boolean get() = appRoutes.others == SiteRules.VPN && !restDirect

    /** The apps among [known] that go through the VPN's own connection: when [allUseVpn] nearly all, otherwise those sent there. */
    fun vpnApps(known: Collection<String>): Set<String> {
        val ways = waysOf(SiteRules.VPN)
        return known.filterTo(LinkedHashSet()) { (if (allUseVpn) wayOfApp(it) else appRoutes.apps[it]) in ways }
    }

    /** What [target] stands for: itself, and for the VPN also the connection that has it. */
    private fun waysOf(target: String): Set<String?> = if (target == SiteRules.VPN) setOf(target, plan.lastOrNull()?.id) else setOf(target)

    /** The user's own lists of sites that go [target]: a connection's id, or what [AppRoutes] and [SiteRules] have for it. */
    fun ownRulesTo(target: String): List<OwnRule> = waysOf(target).let { ways -> ownRules.filter { it.on && it.target in ways } }

    /** The countries and services whose sites go [target]. */
    fun rulesTo(target: String): List<String> = waysOf(target).let { ways -> rules.filterValues { it in ways }.keys.toList() }

    /** Puts the apps [on] into the VPN and takes [off] out of it. What was chosen for all others stays as it is. */
    fun withVpnApps(on: Collection<String>, off: Collection<String>): Vault {
        // Without a choice they are in it by themselves, except for those that look for devices nearby.
        val (free, chosen) = on.partition { allUseVpn && !isNearbyApp(it) }
        val direct = off.filter { allUseVpn && !isNearbyApp(it) }
        return copy(appRoutes = appRoutes.copy(apps = appRoutes.apps - free.toSet() - off.toSet() + chosen.associateWith { SiteRules.VPN } + direct.associateWith { AppRoutes.DIRECT }, vpnOnly = appRoutes.vpnOnly - off.toSet()).settled())
    }

    /**
     * Makes [pkgs] the apps that never go out but through a VPN connection ([AppRoutes.vpnOnly]). One that has
     * a connection of its own keeps it. Those that were so before go on through the VPN while it is on.
     */
    fun withVpnOnly(pkgs: Set<String>): Vault {
        val ways = appRoutes.apps
        // Like all others again, which are in it by themselves.
        val free = (appRoutes.vpnOnly - pkgs).filter { ways[it] == SiteRules.VPN && allUseVpn && !isNearbyApp(it) }
        val changed = pkgs.filter { ways[it] == AppRoutes.DIRECT || ways[it] == AppRoutes.BLOCK }
        return copy(appRoutes = appRoutes.copy(apps = ways - free.toSet() - changed.toSet(), vpnOnly = pkgs).settled())
    }

    /**
     * What runs in the place of the [chain] while the user has none on, for the apps that may only use the VPN and
     * have no connection of their own: what "Connect" would start, but nobody else's traffic goes into it.
     */
    val alone: List<ChainEntry>
        get() = if (!on || chain.isNotEmpty() || appRoutes.vpnOnly.none { appRoutes.apps[it] == SiteRules.VPN }) emptyList()
        else runnable(plan).map { it.copy(vpn = false) }

    /** The network that the traffic of the connection [id] is kept to: that of the first one on its way. */
    fun netOf(id: String): NetPin = (pathOf(id).firstOrNull() ?: id).let { first -> profiles.firstOrNull { it.id == first }?.net } ?: NetPin.ANY

    /**
     * The connections that have to run a second time over another network than [current], the phone's
     * own: for apps that may only use that one, while the connection they go through follows the phone.
     */
    fun copies(current: NetPin): List<NetCopy> {
        val vpn = chain.lastOrNull()?.vpn == true
        if (current == NetPin.ANY || !vpn && !on) return emptyList()
        val top = plan.lastOrNull()?.id ?: return emptyList()
        val runs = (running + alone.map { it.id } + appConnections()).toSet()
        val byRules = if (!vpn) emptyList() else connectionsIn(siteTargets.map { if (it == SiteRules.VPN) top else it })
        return appRoutes.pinned.filter { (app, net) -> net != current && (vpn || app in appRoutes.vpnOnly) }.flatMap { (app, net) ->
            val own = appRoutes.apps[app]
            val way = wayOfApp(app)
            val byFilters = if (!vpn || way == AppRoutes.BLOCK) emptyList() else connectionsIn(appRoutes.filterTargets(app).map { if (it == SiteRules.VPN) top else it })
            byFilters.map { it to net } + when {
                way == AppRoutes.BLOCK -> emptyList()
                // Rules hold for it, though nothing else goes into the VPN.
                way == AppRoutes.DIRECT -> if (own == null && restDirect && !appRoutes.onlyListed) byRules else emptyList()
                else -> byRules + (if (way == SiteRules.VPN) top else way)
            }.map { it to net }
        }.distinct().filter { (id, _) -> id in runs && netOf(id) == NetPin.ANY }
            .map { (id, net) -> NetCopy(pathOf(id).ifEmpty { listOf(id) }, net) }
            .filter { c -> c.path.all { id -> profiles.any { it.id == id && it.canRunTwice } } }
    }

    /** Every connection that the user started, each after the one it goes through. */
    val running: List<String> get() = chain.map { it.id } + proxies.map { it.id }

    /** There is something for [Store.runLast] to bring back. */
    val hasLast: Boolean get() = lastChain.isNotEmpty() || lastProxies.isNotEmpty()

    /** The way to the running [id]: the connections it goes through, the direct one first, and itself. */
    fun pathOf(id: String): List<String> {
        val i = chain.indexOfFirst { it.id == id }
        if (i >= 0) return chain.take(i + 1).map { it.id }
        val e = proxies.firstOrNull { it.id == id } ?: return alone.map { it.id }.let { ids -> ids.take(ids.indexOf(id) + 1) }
        return (if (e.via.isEmpty()) emptyList() else pathOf(e.via)) + id
    }

    /** [id] and everything that goes through it, that last one first. Empty if it does not run. */
    fun above(id: String): List<String> {
        if (id !in running) return emptyList()
        val i = chain.indexOfFirst { it.id == id }
        val all = if (i >= 0) chain.drop(i).map { it.id }.toMutableList() else mutableListOf(id)
        proxies.forEach { if (it.via in all && it.id !in all) all += it.id }
        return all.asReversed()
    }

    /** Without [id] and everything that goes through it. */
    fun without(id: String): Vault {
        val gone = above(id).toSet()
        return copy(chain = chain.filter { it.id !in gone }, proxies = proxies.filter { it.id !in gone })
    }

    /** With [id] as a proxy of its own, through the running [via] if that isn't empty. Null if that can't be. */
    fun withProxy(id: String, via: String): Vault? {
        if (id in running || (via.isNotEmpty() && via !in running)) return null
        return copy(proxies = proxies + ProxyEntry(id, via))
    }

    /**
     * With [id] holding the device's traffic, through the running proxy [via] if that isn't empty. A
     * proxy that already runs keeps its own way. Null while another connection has the traffic.
     */
    fun withVpn(id: String, via: String): Vault? {
        if (chain.isNotEmpty()) return null
        val below = if (id in running) pathOf(id) - id else if (via.isEmpty()) emptyList() else pathOf(via).ifEmpty { return null }
        return copy(
            chain = below.map { ChainEntry(it) } + ChainEntry(id, vpn = true),
            proxies = proxies.filter { it.id != id && it.id !in below },
        )
    }

    /**
     * With [entries] as the way of the device's traffic, each through the one before it. What runs on the
     * same way already goes on; what was only there for the old way is gone.
     */
    fun withPlan(entries: List<ChainEntry>): Vault {
        val ids = runnable(entries).map { it.id }
        if (ids.isEmpty()) return this
        var v = withoutVpn(keep = ids.toSet())
        ids.forEachIndexed { i, id -> if (id in v.running && v.pathOf(id) != ids.take(i + 1)) v = v.without(id) }
        ids.dropLast(1).forEachIndexed { i, id -> if (id !in v.running) v = v.withProxy(id, if (i == 0) "" else ids[i - 1]) ?: return this }
        return v.withVpn(ids.last(), ids.dropLast(1).lastOrNull().orEmpty()) ?: this
    }

    /** Without the connection that has the device's traffic, and without those that only it went through, but for [keep]. */
    fun withoutVpn(keep: Set<String> = emptySet()): Vault {
        val top = chain.lastOrNull()?.takeIf { it.vpn } ?: return this
        return chain.dropLast(1).asReversed().fold(without(top.id).settled()) { v, e ->
            if (e.id in keep || v.proxies.any { it.via == e.id }) v else v.without(e.id)
        }
    }

    /** When nothing in the chain has the device's traffic any more, what is left of it are proxies. */
    fun settled(): Vault {
        if (chain.isEmpty() || chain.last().vpn) return this
        val left = chain.mapIndexed { i, e -> ProxyEntry(e.id, if (i == 0) "" else chain[i - 1].id) }
        return copy(chain = emptyList(), proxies = left + proxies)
    }

    /** The connections to list: all of them, less the saved Keyhan one while Keyhan is off. */
    val shownProfiles: List<Profile> get() = if (keyhanOn) profiles else profiles.filterNot { it.isKeyhan }

    /**
     * Turns Keyhan on or off. Off takes it out of the chain, with what ran on top of it, and gives its
     * apps back to the VPN's connection, so nothing waits for it. The licence stays saved.
     */
    fun withKeyhan(on: Boolean): Vault {
        if (on) return copy(keyhanOn = true)
        val ids = profiles.filter { it.isKeyhan }.map { it.id }.toSet()
        val chain = chain.takeWhile { it.id !in ids }
        val stopped = ids.flatMap(::above).toSet()
        return copy(
            keyhanOn = false,
            chain = chain,
            lastChain = lastChain.takeWhile { it.id !in ids },
            proxies = ids.fold(this) { v, id -> v.without(id) }.proxies,
            lastProxies = lastProxies.filter { it.id !in ids },
            profiles = profiles.map { if (it.active && it.id in stopped) it.copy(active = false) else it },
            appRoutes = ids.fold(appRoutes) { r, id -> r.without(id) },
            savedRoutes = savedRoutes.map { p -> p.copy(appRoutes = ids.fold(p.appRoutes) { r, id -> r.without(id) }) },
            paused = paused - ids,
        )
    }

    /**
     * Connections that must run next to the chain because apps or rules were given to them: while a VPN is
     * on, and otherwise only those of apps that may use nothing else ([AppRoutes.vpnOnly]). Not those
     * already in the chain. [apps] false leaves out those of apps.
     */
    fun appConnections(apps: Boolean = true): List<String> {
        val vpn = chain.lastOrNull()?.vpn == true
        if (!vpn && (!apps || !on || appRoutes.vpnOnly.isEmpty())) return emptyList()
        val shown = shownProfiles.map { it.id }.toSet()
        val wanted = if (!vpn) appRoutes.vpnOnly.mapNotNull { appRoutes.apps[it] }
        else (if (apps) appRoutes.connections else emptyList()) + ruleConnections.filter { it in shown }
        val others = running + alone.map { it.id }
        return wanted.distinct().filter { id -> id !in paused && id !in others && profiles.any { it.id == id } }
    }

    /**
     * True while the VPN carries traffic for Keyhan, all of it or that of some apps. Keyhan leads to
     * a company network, so private addresses have to go into the VPN then.
     */
    val keyhanInVpn: Boolean
        get() {
            val top = chain.lastOrNull()?.takeIf { it.vpn } ?: return false
            val ids = profiles.filter { it.isKeyhan }.map { it.id }
            return top.id in ids || appRoutes.connections.any { it in ids }
        }
}

/** The way to a connection, the direct one first, that also has to run over [net]. */
data class NetCopy(val path: List<String>, val net: NetPin) {
    companion object {
        /** What a connection's second run is known by, next to the first with its [id]. */
        fun key(id: String, net: NetPin) = "$id@$net"
    }
}

/**
 * Who has no internet: [apps], or with [allBut] everybody else. Of those, [mobile] get it after all, over
 * mobile data only, [tunneled] through their VPN connections only, and the [looked] ones as usual, unless
 * they are blocked: they are here to be looked at.
 */
data class Wall(val apps: Set<String>, val allBut: Boolean, val mobile: Set<String> = emptySet(), val looked: Set<String> = emptySet(), val tunneled: Set<String> = emptySet()) {
    /** Somebody has to carry what they send. */
    val carries: Boolean get() = mobile.isNotEmpty() || looked.isNotEmpty() || tunneled.isNotEmpty()
}

/**
 * A named set of answers to "what goes where": the ways of apps, the rules for sites and addresses, and
 * what happens to all the rest. One is in use at a time, and what the user changes is changed in that one.
 */
@Serializable
data class RouteProfile(
    val id: String = newId(),
    val name: String = "",
    val appRoutes: AppRoutes = AppRoutes(),
    val siteRules: Map<String, String> = emptyMap(),
    val ownRules: List<OwnRule> = emptyList(),
    val restDirect: Boolean = false,
) {
    fun filledFrom(v: Vault): RouteProfile = copy(appRoutes = v.appRoutes, siteRules = v.rules, ownRules = v.ownRules, restDirect = v.restDirect)

    /** Without the connection [id], which was deleted. */
    fun without(id: String): RouteProfile = copy(
        appRoutes = appRoutes.without(id),
        siteRules = siteRules.filterValues { it != id },
        ownRules = ownRules.freeOf(id),
    )

    /** What it does, in a few words: "All apps blocked, but 2 use the VPN, 3 direct · 1 rule". */
    val summary: String
        get() {
            val ways = appRoutes.apps.values
            val own = ways.count { it != AppRoutes.DIRECT && it != AppRoutes.BLOCK && it != SiteRules.VPN }
            val vpn = ways.count { it == SiteRules.VPN }
            val direct = ways.count { it == AppRoutes.DIRECT }
            val blocked = ways.count { it == AppRoutes.BLOCK }
            val rules = siteRules.size + ownRules.count { it.on }
            val rest = when {
                appRoutes.othersBlocked -> "All apps blocked"
                appRoutes.onlyListed || restDirect -> "All apps direct"
                else -> "All apps use the VPN"
            }
            val but = listOfNotNull(
                "$vpn ${if (vpn == 1) "uses" else "use"} the VPN".takeIf { vpn > 0 && !rest.endsWith("VPN") },
                "$own on ${if (own == 1) "its" else "their"} own connection".takeIf { own > 0 }, "$direct direct".takeIf { direct > 0 }, "$blocked blocked".takeIf { blocked > 0 },
                appRoutes.pinned.size.let { n -> "$n only on Wi-Fi or mobile data".takeIf { n > 0 } },
            )
            return rest + (if (but.isEmpty()) "" else ", but " + but.joinToString(", ")) +
                when (rules) {
                    0 -> ""
                    1 -> " · 1 rule"
                    else -> " · $rules rules"
                }
        }

    companion object {
        /** The one that holds what was set before there were profiles. */
        const val FIRST = "first"
        const val FIRST_NAME = "Default"
    }
}

/** What the user typed stays, switched off until it has somewhere to go, when the connection [id] is deleted. */
fun List<OwnRule>.freeOf(id: String): List<OwnRule> = map { if (it.target == id) it.copy(target = SiteRules.VPN, on = false) else it }

/** Which connection each app uses while the VPN is on. */
@Serializable
data class AppRoutes(
    /**
     * Package name, or on a Mac the app's path → the id of its connection, [DIRECT], [BLOCK], or
     * [SiteRules.VPN] for the VPN's own connection, whatever the rest does. Apps not listed use that too,
     * unless [othersDirect], [othersBlocked] or [Vault.restDirect] says otherwise.
     */
    val apps: Map<String, String> = emptyMap(),
    /** Apps not listed stay out of the VPN. Only counts once some app is to use it; see [onlyListed]. */
    val othersDirect: Boolean = false,
    /** From before Tunely had a switch of its own: blocked apps stayed so without a connection. Only counts while [Vault.power] is null. */
    val keepBlocked: Boolean = false,
    /** Apps not listed have no internet, so only the listed ones do. Wins over [othersDirect]. */
    val othersBlocked: Boolean = false,
    /** Package name → the one kind of network it may use, whichever way it goes. Read [pinned] instead. */
    val nets: Map<String, NetPin> = emptyMap(),
    /**
     * Android: apps that go through a VPN connection or nowhere, also while the VPN is off for all others.
     * Which one is in [apps], as for any other; see [settled].
     */
    val vpnOnly: Set<String> = emptySet(),
    /** Package name, or [EVERY] → what happens to its traffic to some places. No list in it is empty. */
    @SerialName("denied") val filters: Map<String, List<Filter>> = emptyMap(),
) {
    /** The apps that may only use one kind of network. They have to be in the VPN for that, the direct ones too. */
    val pinned: Map<String, NetPin> get() = if (nets.isEmpty()) nets else nets.filter { (app, net) -> net != NetPin.ANY && app !in ALWAYS_OUTSIDE }

    fun withNet(app: String, net: NetPin): AppRoutes = copy(nets = if (net == NetPin.ANY) nets - app else nets + (app to net))

    /**
     * After [apps] changed: a [vpnOnly] app that lost its connection uses the VPN's own, and never what all
     * others do. One that was sent [DIRECT] or to [BLOCK] is not one any more.
     */
    fun settled(): AppRoutes {
        if (vpnOnly.isEmpty()) return this
        val left = vpnOnly.filterTo(LinkedHashSet()) { apps[it] != DIRECT && apps[it] != BLOCK && it !in ALWAYS_OUTSIDE }
        return copy(apps = apps + (left - apps.keys).associateWith { SiteRules.VPN }, vpnOnly = left)
    }

    /** With [filter] for [app], in the place of what was there about the same traffic. */
    fun withFilter(app: String, filter: Filter): AppRoutes {
        val list = filters[app].orEmpty()
        return copy(filters = filters + (app to if (list.any(filter::sameAs)) list.map { if (it.sameAs(filter)) filter else it } else list + filter))
    }

    /** Without what [app] has about the same traffic as [filter]. */
    fun withoutFilter(app: String, filter: Filter): AppRoutes {
        val list = filters[app].orEmpty().filterNot(filter::sameAs)
        return copy(filters = if (list.isEmpty()) filters - app else filters + (app to list))
    }

    /** Where filters send traffic: that of [app], or of any app. */
    fun filterTargets(app: String? = null): List<String> =
        (if (app == null) filters.values else listOfNotNull(filters[app], filters[EVERY])).flatten().filter { it.on && it.routes }.map { it.target }.distinct()

    /** A filter is about private addresses, which otherwise don't come to Tunely. */
    val filtersPrivate: Boolean get() = filters.values.any { list -> list.any { it.on && it.target != DIRECT && it.target != Filter.ALLOW && SiteText.isPrivate(it.site) } }

    private val blocking: Int get() = filters.values.sumOf { list -> list.count { it.on && it.target == BLOCK } }

    /** What of [filters] the VPN has to be made anew for. All else is looked up for each connection. */
    val filterNeeds: List<Any> get() = listOf(filters.mapValues { (_, l) -> l.filter { it.on && it.target != Filter.ALLOW }.map { it.target }.toSet() }.filterValues { it.isNotEmpty() }, filtersPrivate)

    /** Without the connection [id], which was deleted: its apps are freed, and its filters stay, switched off. */
    fun without(id: String): AppRoutes = assign(id, emptyList()).copy(
        filters = filters.mapValues { (_, l) -> l.map { if (it.target == id) it.copy(target = SiteRules.VPN, on = false) else it } },
    )

    /** Where apps not listed go: [DIRECT], [BLOCK] or [SiteRules.VPN]. */
    val others: String get() = if (othersBlocked) BLOCK else if (othersDirect) DIRECT else SiteRules.VPN

    fun withOthers(way: String): AppRoutes = copy(othersDirect = way == DIRECT, othersBlocked = way == BLOCK)

    /** The blocked apps among those listed. */
    val blocked: Set<String> get() = apps.filterValues { it == BLOCK }.keys - ALWAYS_OUTSIDE

    /** [pinned], without those that have no internet anyway. */
    val kept: Map<String, NetPin> get() = pinned.filterKeys { app -> (apps[app] ?: others) != BLOCK }

    /** What the firewall does, in a few words: "2 apps blocked, 1 app only on Wi-Fi". Empty for nothing. */
    val firewallSummary: String
        get() {
            val wifi = kept.count { it.value == NetPin.WIFI }
            val mobile = kept.size - wifi
            fun apps(n: Int) = if (n == 1) "1 app" else "$n apps"
            return listOfNotNull(
                if (othersBlocked) "Only apps you chose have internet" else "${apps(blocked.size)} blocked".takeIf { blocked.isNotEmpty() },
                "${apps(wifi)} only on Wi-Fi".takeIf { wifi > 0 }, "${apps(mobile)} only on mobile data".takeIf { mobile > 0 },
                "${apps(vpnOnly.size)} only through the VPN".takeIf { vpnOnly.isNotEmpty() },
                blocking.let { n -> (if (n == 1) "1 destination blocked" else "$n destinations blocked").takeIf { n > 0 } },
            ).joinToString(", ")
        }

    /** There is something here that holds without a VPN connection too. */
    val guards: Boolean get() = othersBlocked || blocked.isNotEmpty() || kept.isNotEmpty() || blocking > 0 || vpnOnly.isNotEmpty()

    /**
     * What the firewall has to do by itself while no connection has the VPN and the phone uses the network
     * [current]. Null for nothing. An app that is on its own network anyway is left alone, which costs nothing.
     * The [looked] ones are taken in on every network, the blocked ones among them too, to see what they try.
     * A [vpnOnly] one is never left alone.
     */
    fun wall(current: NetPin, looked: Set<String> = emptySet()): Wall? {
        val away = (kept - vpnOnly).filterValues { it != current }
        // Wi-Fi that the phone itself doesn't use is not there, or has no internet. Mobile data can be asked for.
        val mobile = away.filterValues { it == NetPin.MOBILE }.keys
        if (othersBlocked) return Wall(apps.filterValues { it != BLOCK }.keys - away.keys - looked - vpnOnly + ALWAYS_OUTSIDE, allBut = true, mobile, looked, vpnOnly)
        return (blocked + away.keys + looked + vpnOnly).takeIf { it.isNotEmpty() }?.let { Wall(it, allBut = false, mobile, looked, vpnOnly) }
    }

    /** The connections chosen for at least one app. */
    val connections: List<String> get() = apps.values.filter { it != DIRECT && it != BLOCK && it != SiteRules.VPN }.distinct()

    /** Some app goes another way than the VPN's own, so inside the VPN each one has to be told apart. */
    val splits: Boolean get() = connections.isNotEmpty() || BLOCK in apps.values || othersBlocked || pinned.isNotEmpty() || vpnOnly.isNotEmpty()

    /** True when only apps sent there use the VPN. With none, that would leave nothing in it. */
    val onlyListed: Boolean get() = othersDirect && !othersBlocked && (connections.isNotEmpty() || SiteRules.VPN in apps.values)

    /** The apps let into the VPN when it is [onlyListed]. Those without internet too: it is refused there. */
    val inside: Set<String> get() = apps.filterValues { it != DIRECT }.keys + pinned.keys - ALWAYS_OUTSIDE

    /**
     * The apps left out of the VPN otherwise, besides Tunely itself. With [localDirect] ("Local network
     * goes direct"), also those of [LocalWifiApps] without a connection of their own.
     */
    fun outside(localDirect: Boolean): Set<String> =
        apps.filterValues { it == DIRECT }.keys - pinned.keys + ALWAYS_OUTSIDE +
            (if (localDirect && !othersBlocked) LocalWifiApps.packages - inside else emptySet())

    fun appsOf(target: String): List<String> = apps.filterValues { it == target }.keys.toList()

    /** Makes [pkgs] the apps of [target]: they leave whatever they used, and its other apps are freed. */
    fun assign(target: String, pkgs: Collection<String>): AppRoutes =
        copy(apps = apps.filterValues { it != target } + pkgs.associateWith { target }).settled()

    companion object {
        /** In [apps]: stays out of the VPN and uses the phone's own internet. */
        const val DIRECT = "direct"

        /** In [apps]: has no internet while Tunely is on, with a VPN connection and without. Also a rule's target. */
        const val BLOCK = "block"

        /** Not in [apps]: stands for [vpnOnly] where the apps of a way are picked. */
        const val VPN_ONLY = "vpn-only"

        /** In [filters]: every app. */
        const val EVERY = "*"

        const val ANDROID_AUTO = "com.google.android.projection.gearhead"

        /**
         * Apps that don't work inside any VPN, so they are never put in it, whatever [apps] says.
         * Android Auto talks to the car over the car's own Wi-Fi and won't connect from inside a VPN.
         * The apps it shows, such as maps and music, are separate and keep using the VPN.
         */
        val ALWAYS_OUTSIDE = setOf(ANDROID_AUTO)
    }
}

/** One server in a subscription, as last downloaded. */
@Serializable
data class SubNode(
    val link: String,
    val name: String,
    /** vless, vmess, trojan, shadowsocks */
    val protocol: String = "",
    val host: String = "",
    val port: Int = 0,
)

/**
 * A V2Ray subscription link. Its servers are kept here; the ones picked for the home screen are
 * ordinary saved connections with [Profile.subId] set, and follow the subscription on update.
 */
@Serializable
data class Subscription(
    val id: String = newId(),
    val name: String = "",
    val url: String = "",
    val nodes: List<SubNode> = emptyList(),
    /** When the last update succeeded (ms), or 0 if it never has. */
    val updatedAt: Long = 0,
    /** Why the last update failed, or empty. */
    val error: String = "",
    /** From the subscription-userinfo header, in bytes and seconds; 0 when not given. */
    val upload: Long = 0,
    val download: Long = 0,
    val total: Long = 0,
    val expire: Long = 0,
) {
    val displayName: String
        get() = name.ifBlank { url.substringAfter("://").substringBefore('/').ifBlank { "Subscription" } }
}

/**
 * Which way the VPN's DNS questions go.
 *
 * REMOTE     The far end of the chain resolves names (hev's mapped DNS). No DNS server of ours.
 * TUNNEL     Our DNS servers, asked through the whole chain (the VPN connection's proxy).
 * FIRST_HOP  Our DNS servers, asked through the first connection of the chain only.
 * DIRECT     Our DNS servers, asked from the phone's own network, outside the VPN.
 */
@Serializable
enum class DnsRoute { REMOTE, TUNNEL, FIRST_HOP, DIRECT }

@Serializable
data class DnsSettings(
    val route: DnsRoute = DnsRoute.REMOTE,
    /**
     * Servers to ask, in order; the next one is tried if one fails. Each is one of:
     * 1.1.1.1 or 1.1.1.1:53 (plain DNS), tcp://1.1.1.1 (plain DNS over TCP),
     * https://cloudflare-dns.com/dns-query (DoH), tls://dns.google or tls://dns.google:853 (DoT).
     */
    val servers: List<String> = listOf("https://cloudflare-dns.com/dns-query", "tls://dns.google"),
    /** Keep answers for their TTL, so a name is asked once. */
    val cache: Boolean = true,
    /**
     * Android, and only in the global settings: [servers] are asked while no connection has the VPN too, then
     * directly. Otherwise names are looked up as if Tunely weren't there, by the DNS server of the network.
     */
    val alone: Boolean = false,
)

/** How much the ad blocker's list holds: the more, the likelier it is that an app or a site misses something. */
@Serializable
enum class AdList { LIGHT, NORMAL, PRO }

@Serializable
data class AdSettings(
    val on: Boolean = false,
    val list: AdList = AdList.NORMAL,
    /** Also a list for Persian sites and apps. */
    val iran: Boolean = true,
    /** Sites that are never blocked, with all names under them. */
    val allowed: Set<String> = emptySet(),
)
