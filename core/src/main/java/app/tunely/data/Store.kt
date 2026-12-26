package app.tunely.data

import app.tunely.Host
import app.tunely.openvpn.OvpnConfig
import app.tunely.tunnel.VpnConfigException
import app.tunely.tunnel.at
import app.tunely.tunnel.wireGuardProfile
import app.tunely.wireguard.WgConfig
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * Profiles, secrets and known host keys live in one file encrypted by the [Host], which
 * also keeps the small UI settings, in plain.
 */
object Store {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = false }
    private val exportJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }

    private lateinit var file: File

    private val _vault = MutableStateFlow(Vault())
    val vault: StateFlow<Vault> = _vault

    /** 0 = follow system, 1 = light, 2 = dark */
    val theme = MutableStateFlow(0)

    val profiles: List<Profile> get() = _vault.value.profiles

    fun init() {
        if (::file.isInitialized) return
        file = File(Host.current.files, "vault.bin")
        theme.value = Host.current.setting("theme", 0)
        load()
    }

    @Synchronized
    private fun load() {
        if (!file.exists()) return
        try {
            val text = Host.current.decrypt(file.readBytes()).decodeToString()
            val v = migrate(json.decodeFromString(Vault.serializer(), text))
            // Also for a licence saved before Keyhan had a switch.
            _vault.value = if (v.keyhanOn) v else v.withKeyhan(false)
        } catch (e: Exception) {
            LogBus.e(null, "Could not read saved profiles: ${e.javaClass.simpleName}")
        }
    }

    /**
     * Before the chain existed, each profile ran on its own with a VPN switch. Running profiles
     * become a chain in list order, with one VPN (if any) on top. Gives the same routes as before
     * except that proxies now stack; most people ran one connection at a time.
     */
    private fun migrate(v: Vault): Vault {
        if (v.chain.isNotEmpty() || v.profiles.none { it.active }) return v
        val running = v.profiles.filter { it.active }
        val vpn = running.lastOrNull { it.vpn }
        val chain = (running - setOfNotNull(vpn)).map { ChainEntry(it.id, false) } + listOfNotNull(vpn?.let { ChainEntry(it.id, true) })
        return v.copy(chain = chain)
    }

    @Synchronized
    private fun save(v: Vault) {
        _vault.value = v
        val bytes = Host.current.encrypt(json.encodeToString(Vault.serializer(), v).encodeToByteArray())
        val tmp = File(file.path + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(file)) {
            file.writeBytes(bytes)
            tmp.delete()
        }
    }

    fun profile(id: String?): Profile? = id?.let { pid -> profiles.firstOrNull { it.id == pid } }

    /** Jump hosts in order, then the profile itself. Null if a hop was deleted. */
    fun chainFor(p: Profile): List<Profile>? {
        if (!p.isSsh) return listOf(p)
        val hops = p.jumpIds.map { id -> profile(id) ?: return null }
        return hops + p
    }

    // ---- The running chain ----

    val chain: List<ChainEntry> get() = _vault.value.chain

    /** True when the last running connection is a VPN: nothing more can be started on top. */
    val chainClosed: Boolean get() = chain.lastOrNull()?.vpn == true

    /** The entry just below [id] in the chain, which [id] connects through. Null for the first. */
    fun below(id: String): ChainEntry? {
        val i = chain.indexOfFirst { it.id == id }
        return if (i > 0) chain[i - 1] else null
    }

    /**
     * Puts [id] on top of the chain. Refused (false) if the chain is closed by a VPN or [id] is
     * already running.
     */
    @Synchronized
    fun push(id: String, vpn: Boolean): Boolean {
        val v = _vault.value
        if (v.chain.lastOrNull()?.vpn == true || v.chain.any { it.id == id } || !canRun(id)) return false
        val chain = v.chain + ChainEntry(id, vpn)
        save(v.copy(
            chain = chain,
            // The session to bring back with the start button: the chain as last built.
            lastChain = chain,
            // A proxy takes nobody's traffic by itself, so it leaves the firewall as it is.
            power = if (vpn) true else v.power,
            profiles = v.profiles.map { if (it.id == id) it.copy(active = true, vpn = vpn) else it },
        ))
        return true
    }

    /**
     * The Mac's way to start [id]: with [vpn] it gets the Mac's traffic, otherwise it is a proxy of its
     * own. It goes directly, or through the running connection [via]. False if that can't be.
     */
    @Synchronized
    fun startNextTo(id: String, vpn: Boolean, via: String = ""): Boolean {
        val v = _vault.value.settled()
        if (!canRun(id)) return false
        val next = (if (vpn) v.withVpn(id, via) else v.withProxy(id, via)) ?: return false
        save(next.copy(
            lastChain = next.chain,
            lastProxies = next.proxies,
            profiles = next.profiles.map { if (it.id == id) it.copy(active = true, vpn = vpn) else it },
        ))
        return true
    }

    /** The Mac's way to run [Vault.plan]; see [Vault.withPlan]. Returns what ran and has to stop, or start again. */
    @Synchronized
    fun runPlan(entries: List<ChainEntry>): List<String> = change(_vault.value.settled().withPlan(entries)) { it.copy(lastChain = it.chain, lastProxies = it.proxies) }

    /** See [Vault.withoutVpn]. Returns what ran and has to stop. The firewall stays as it is. */
    @Synchronized
    fun stopVpn(): List<String> = _vault.value.on.let { on -> change(_vault.value.withoutVpn()) { it.copy(power = if (on) true else it.power) } }

    private fun change(next: Vault, also: (Vault) -> Vault): List<String> {
        val v = _vault.value
        val ids = next.running.toSet()
        save(also(next).copy(profiles = next.profiles.map { it.copy(active = it.id in ids) }))
        fun Vault.hasVpn(id: String) = chain.any { it.id == id && it.vpn }
        return v.running.filter { it !in ids || v.pathOf(it) != next.pathOf(it) || v.hasVpn(it) != next.hasVpn(it) }
    }

    /** See [Vault.settled]. */
    @Synchronized
    fun settle() {
        val v = _vault.value
        if (v.settled() != v) save(v.settled())
    }

    /** What ran the last time runs again, less what [supported] leaves out and what went through that. */
    @Synchronized
    fun runLast(supported: (Profile) -> Boolean) {
        val v = _vault.value
        val before = if (v.running.isEmpty()) v.copy(chain = v.lastChain, proxies = v.lastProxies) else v
        val next = before.running.filterNot { id -> canRun(id) && profile(id)?.let(supported) == true }
            .fold(before) { left, id -> left.without(id) }.settled()
        val ids = next.running.toSet()
        save(next.copy(profiles = v.profiles.map { it.copy(active = it.id in ids) }))
    }

    /** Takes [id] and everything on top of it out of the chain. Returns the ids removed, top first. */
    @Synchronized
    fun removeFrom(id: String): List<String> {
        val v = _vault.value
        val removed = v.above(id)
        if (removed.isEmpty()) {
            if (profile(id)?.active == true) setActive(id, false)
            return emptyList()
        }
        save(v.without(id).copy(power = if (v.on) true else v.power, profiles = v.profiles.map { if (it.id in removed) it.copy(active = false) else it }))
        return removed
    }

    /** Turns Tunely on, for its firewall, or off, with every connection; see [Vault.on]. */
    @Synchronized
    fun setPower(on: Boolean) {
        if (!on) clearChain()
        save(_vault.value.copy(power = on))
    }

    /** The Mac's firewall, on or off. There, the connections run on without it. */
    @Synchronized
    fun setFirewall(on: Boolean) {
        save(_vault.value.copy(power = on))
    }

    @Synchronized
    fun setOnNewApp(what: OnNewApp) {
        save(_vault.value.copy(onNewApp = what))
    }

    /** Stops every connection; remembers the chain for the Quick Settings tile. The firewall stays on. */
    @Synchronized
    fun clearChain() {
        val v = _vault.value
        save(v.copy(
            power = if (v.on) true else v.power,
            chain = emptyList(),
            proxies = emptyList(),
            lastChain = if (v.running.isEmpty()) v.lastChain else v.chain,
            lastProxies = if (v.running.isEmpty()) v.lastProxies else v.proxies,
            profiles = v.profiles.map { it.copy(active = false) },
        ))
    }

    /**
     * Sets the chain to [entries] (dropping deleted profiles, and anything after a VPN or after a
     * gap, so no connection silently goes direct when it used to go through another).
     */
    @Synchronized
    fun setChain(entries: List<ChainEntry>) {
        val v = _vault.value
        val ok = mutableListOf<ChainEntry>()
        for (e in entries) {
            if (!canRun(e.id) || ok.any { it.id == e.id }) break
            ok += e
            if (e.vpn) break
        }
        val ids = ok.map { it.id }.toSet()
        save(v.copy(chain = ok, power = if (ok.lastOrNull()?.vpn == true) true else v.power, profiles = v.profiles.map { it.copy(active = it.id in ids) }))
    }

    /** What "Connect" starts from now on; see [Vault.plan]. */
    @Synchronized
    fun setPlan(entries: List<ChainEntry>) {
        val v = _vault.value
        save(v.copy(lastChain = v.runnable(entries)))
    }

    /** Lists the connections in the order of [ids]. Those not in it keep their order, after the others. */
    @Synchronized
    fun setOrder(ids: List<String>) {
        val v = _vault.value
        val place = ids.withIndex().associate { (i, id) -> id to i }
        save(v.copy(profiles = v.profiles.sortedBy { place[it.id] ?: ids.size }))
    }

    /** After a reboot: the chain from the bottom, up to the first connection without "Start on boot". Nothing if Tunely was turned off. */
    fun bootChain(): List<ChainEntry> = chain.ifEmpty { if (_vault.value.power == false) emptyList() else _vault.value.lastChain }
        .takeWhile { e -> profile(e.id)?.autoStart == true }

    /** The chain to bring back from the tile: the last one used, or the first connection as proxy. */
    fun tileChain(): List<ChainEntry> = _vault.value.lastChain.ifEmpty {
        _vault.value.shownProfiles.firstOrNull { it.autoStart }?.let { listOf(ChainEntry(it.id, it.vpn)) }.orEmpty()
    }

    @Synchronized
    fun upsert(p: Profile) {
        val v = _vault.value
        val list = v.profiles.toMutableList()
        val i = list.indexOfFirst { it.id == p.id }
        // Whether it runs is the chain's business, not the editor's: keep the stored value.
        val fixed = p.copy(active = p.id in v.running)
        val moved = i >= 0 && list[i].exitKey != fixed.exitKey
        if (i >= 0) list[i] = fixed else list.add(fixed)
        save(v.copy(profiles = list, exitIps = if (moved) v.exitIps - p.id else v.exitIps))
    }

    /** Saves where [checked] comes out, unless it was deleted or pointed at another server meanwhile. */
    @Synchronized
    fun putExitIp(checked: Profile, ip: ExitIp) {
        if (profile(checked.id)?.exitKey != checked.exitKey) return
        val v = _vault.value
        save(v.copy(exitIps = v.exitIps + (checked.id to ip)))
    }

    @Synchronized
    fun delete(id: String) {
        val v = _vault.value
        val list = v.profiles.filterNot { it.id == id }.map { it.copy(jumpIds = it.jumpIds - id) }
        val left = v.without(id)
        val keep = left.running.toSet()
        save(v.copy(
            profiles = list.map { if (it.active && it.id !in keep) it.copy(active = false) else it },
            chain = left.chain,
            proxies = left.proxies,
            lastChain = v.lastChain.filter { it.id != id },
            lastProxies = v.copy(chain = v.lastChain, proxies = v.lastProxies).without(id).proxies,
            appRoutes = v.appRoutes.without(id),
            siteRules = v.siteRules?.filterValues { it != id },
            ownRules = v.ownRules.freeOf(id),
            savedRoutes = v.savedRoutes.map { it.without(id) },
            exitIps = v.exitIps - id,
            paused = v.paused - id,
        ))
    }

    @Synchronized
    fun setActive(id: String, active: Boolean) {
        val v = _vault.value
        if (v.profiles.none { it.id == id && it.active != active }) return
        save(v.copy(profiles = v.profiles.map { if (it.id == id) it.copy(active = active) else it }))
    }

    fun knownHost(key: String): String? = _vault.value.knownHosts[key]

    fun knownHostsFor(alias: String): Map<String, String> =
        _vault.value.knownHosts.filterKeys { it.startsWith("$alias|") }

    @Synchronized
    fun putKnownHost(key: String, value: String) {
        val v = _vault.value
        save(v.copy(knownHosts = v.knownHosts + (key to value)))
    }

    @Synchronized
    fun forgetHost(alias: String) {
        val v = _vault.value
        save(v.copy(knownHosts = v.knownHosts.filterKeys { !it.startsWith("$alias|") }))
    }

    @Synchronized
    fun setDns(dns: DnsSettings) {
        val v = _vault.value
        save(v.copy(dns = dns))
    }

    @Synchronized
    fun setAds(ads: AdSettings) {
        save(_vault.value.copy(ads = ads))
    }

    /**
     * The DNS settings for the VPN right now: those of the connection that holds the VPN (the top of
     * the chain, when it runs as VPN) if it has its own, else the global ones.
     */
    fun effectiveDns(): DnsSettings = _vault.value.effectiveDns

    @Synchronized
    fun setBypassLan(on: Boolean) {
        val v = _vault.value
        save(v.copy(bypassLan = on))
    }

    @Synchronized
    fun setRule(key: String, target: String?) {
        save(_vault.value.withRule(key, target))
    }

    @Synchronized
    fun putOwnRule(rule: OwnRule) {
        save(_vault.value.withOwnRule(rule))
    }

    @Synchronized
    fun deleteOwnRule(id: String) {
        val v = _vault.value
        save(v.copy(ownRules = v.ownRules.filterNot { it.id == id }))
    }

    @Synchronized
    fun setRestDirect(on: Boolean) {
        val v = _vault.value
        save(v.copy(restDirect = on))
    }

    @Synchronized
    fun setIpv6(on: Boolean) {
        val v = _vault.value
        save(v.copy(ipv6 = on))
    }

    /** Makes [pkgs] the apps that use [target]: a connection's id, [AppRoutes.DIRECT] or [AppRoutes.BLOCK]. */
    @Synchronized
    fun setApps(target: String, pkgs: Collection<String>) {
        val v = _vault.value
        save(v.copy(appRoutes = v.appRoutes.assign(target, pkgs)))
    }

    /** Puts the apps [on] into the VPN and takes [off] out of it; see [Vault.withVpnApps]. */
    @Synchronized
    fun setVpnApps(on: Collection<String>, off: Collection<String>) = save(_vault.value.withVpnApps(on, off))

    /** The answer to "send these apps direct?". They aren't suggested again. */
    @Synchronized
    fun answerDirect(asked: Set<String>, yes: Boolean) {
        val v = _vault.value
        val routes = if (yes) v.appRoutes.copy(apps = v.appRoutes.apps + (asked - v.appRoutes.apps.keys).associateWith { AppRoutes.DIRECT }) else v.appRoutes
        save(v.copy(appRoutes = routes, directAsked = v.directAsked + asked))
    }

    /** Sends the traffic of one app to [target]; null removes its rule. */
    @Synchronized
    fun setApp(app: String, target: String?) {
        val v = _vault.value
        val r = v.appRoutes
        save(v.copy(appRoutes = if (target == null) r.copy(apps = r.apps - app, vpnOnly = r.vpnOnly - app) else r.copy(apps = r.apps + (app to target)).settled()))
    }

    /** Makes [pkgs] the apps that may only use the VPN; see [Vault.withVpnOnly]. */
    @Synchronized
    fun setVpnOnly(pkgs: Collection<String>) = save(_vault.value.withVpnOnly(pkgs.toSet()))

    /** The one kind of network that [app] may use, or [NetPin.ANY]. */
    @Synchronized
    fun setNet(app: String, net: NetPin) {
        val v = _vault.value
        save(v.copy(appRoutes = v.appRoutes.withNet(app, net)))
    }

    /** Makes [pkgs] the apps that may only use [net]; its other apps may use any. */
    @Synchronized
    fun setNets(net: NetPin, pkgs: Collection<String>) {
        val v = _vault.value
        save(v.copy(appRoutes = v.appRoutes.copy(nets = v.appRoutes.nets.filterValues { it != net } + pkgs.associateWith { net })))
    }

    /** Whether the requests of [app] are shown. */
    @Synchronized
    fun setWatched(app: String, on: Boolean) {
        val v = _vault.value
        save(v.copy(watched = if (on) v.watched + app else v.watched - app))
    }

    @Synchronized
    fun setWatchAll(on: Boolean) {
        save(_vault.value.copy(watchAll = on))
    }

    /** With [setWatchAll]: also the apps that go direct. */
    @Synchronized
    fun setWatchDirect(on: Boolean) {
        save(_vault.value.copy(watchDirect = on))
    }

    /** Says what happens to the traffic of [app], or with [AppRoutes.EVERY] of every app, that [filter] is about. */
    @Synchronized
    fun putFilter(app: String, filter: Filter) {
        val v = _vault.value
        save(v.copy(appRoutes = v.appRoutes.withFilter(app, filter)))
    }

    @Synchronized
    fun removeFilter(app: String, filter: Filter) {
        val v = _vault.value
        save(v.copy(appRoutes = v.appRoutes.withoutFilter(app, filter)))
    }

    /** What apps without a choice do: [SiteRules.VPN], [AppRoutes.DIRECT] or [AppRoutes.BLOCK]. */
    @Synchronized
    fun setOthers(way: String) {
        val v = _vault.value
        save(v.copy(appRoutes = v.appRoutes.withOthers(way)))
    }

    /** Whether apps without a choice are blocked. What they do otherwise stays as it was. */
    @Synchronized
    fun setOthersBlocked(on: Boolean) {
        val v = _vault.value
        save(v.copy(appRoutes = v.appRoutes.copy(othersBlocked = on)))
    }

    // ---- Routing profiles ----

    /** Uses the routing profile [id] from now on. A running VPN follows by itself. */
    @Synchronized
    fun useRoutes(id: String) {
        val v = _vault.value
        if (id != v.routeProfile) save(v.withRoutes(id))
    }

    @Synchronized
    fun addRoutes(profile: RouteProfile) {
        save(_vault.value.withNewRoutes(profile))
    }

    @Synchronized
    fun renameRoutes(id: String, name: String) {
        save(_vault.value.withRoutesNamed(id, name.trim()))
    }

    @Synchronized
    fun deleteRoutes(id: String) {
        save(_vault.value.withoutRoutes(id))
    }

    // ---- Keyhan ----

    /** Turns Keyhan's section on or off; see [Vault.withKeyhan]. The service still has to stop it. */
    @Synchronized
    fun setKeyhanOn(on: Boolean) {
        save(_vault.value.withKeyhan(on))
    }

    /** [id] is saved, and isn't Keyhan's while Keyhan is off. */
    private fun canRun(id: String): Boolean = _vault.value.shownProfiles.any { it.id == id }

    /** The Keyhan connection. There is one at most: its library can't run twice. */
    val keyhan: Profile? get() = profiles.firstOrNull { it.isKeyhan }

    /** Changes the licence of [id], unless another file ([params]) replaced it meanwhile. */
    @Synchronized
    fun updateKeyhan(id: String, params: String, change: (KeyhanLogin) -> KeyhanLogin) {
        val v = _vault.value
        val old = profile(id)?.keyhan?.takeIf { it.params == params } ?: return
        val new = change(old)
        if (new != old) save(v.copy(profiles = v.profiles.map { if (it.id == id) it.copy(keyhan = new) else it }))
    }

    /** Stops or allows [id] running for the apps given to it. While stopped, those apps have no connection. */
    @Synchronized
    fun setPaused(id: String, on: Boolean) {
        val v = _vault.value
        val paused = if (on) v.paused + id else v.paused - id
        if (paused != v.paused) save(v.copy(paused = paused))
    }

    // ---- Subscriptions ----

    fun subscription(id: String?): Subscription? =
        id?.takeIf { it.isNotEmpty() }?.let { sid -> _vault.value.subscriptions.firstOrNull { it.id == sid } }

    @Synchronized
    fun addSubscription(name: String, url: String): Subscription {
        val sub = Subscription(name = name.trim(), url = url.trim())
        val v = _vault.value
        save(v.copy(subscriptions = v.subscriptions + sub))
        return sub
    }

    @Synchronized
    fun editSubscription(id: String, name: String, url: String) {
        val v = _vault.value
        save(v.copy(subscriptions = v.subscriptions.map { if (it.id == id) it.copy(name = name.trim(), url = url.trim()) else it }))
    }

    /** Removes the subscription and the servers picked from it. Stop those first: see [subscriptionProfiles]. */
    @Synchronized
    fun deleteSubscription(id: String) {
        subscriptionProfiles(id).forEach { delete(it.id) }
        val v = _vault.value
        save(v.copy(subscriptions = v.subscriptions.filterNot { it.id == id }))
    }

    /** The saved connections picked from subscription [id]. */
    fun subscriptionProfiles(id: String): List<Profile> = profiles.filter { it.subId == id }

    /** The saved connection made from [node] of subscription [subId], if it was picked. */
    fun pickedProfile(subId: String, node: SubNode): Profile? =
        profiles.firstOrNull { it.subId == subId && it.xrayLink == node.link }

    /** Puts [node] on the home screen as a saved connection. */
    @Synchronized
    fun pickNode(subId: String, node: SubNode): Profile {
        pickedProfile(subId, node)?.let { return it }
        val p = Profile(kind = Kind.XRAY, name = node.name, host = node.host, port = node.port, xrayLink = node.link, subId = subId)
        upsert(p)
        return p
    }

    /**
     * Saves a fresh download of subscription [id]. Connections picked from it follow their server
     * (see [Subscriptions.match]): the link, address and port are updated, the name is kept.
     */
    @Synchronized
    fun applySubscription(id: String, nodes: List<SubNode>, usage: Subscriptions.Usage, title: String) {
        val v = _vault.value
        val sub = v.subscriptions.firstOrNull { it.id == id } ?: return
        val profiles = v.profiles.map { p ->
            if (p.subId != id) return@map p
            val n = Subscriptions.match(p.xrayLink, p.name, nodes) ?: return@map p
            p.copy(xrayLink = n.link, host = n.host, port = n.port)
        }
        val updated = sub.copy(
            name = sub.name.ifBlank { title.take(60) },
            nodes = nodes,
            updatedAt = System.currentTimeMillis(),
            error = "",
            upload = usage.upload,
            download = usage.download,
            total = usage.total,
            expire = usage.expire,
        )
        val moved = v.profiles.zip(profiles).filter { (old, new) -> old.exitKey != new.exitKey }.map { it.first.id }.toSet()
        save(v.copy(
            profiles = profiles,
            subscriptions = v.subscriptions.map { if (it.id == id) updated else it },
            exitIps = v.exitIps - moved,
        ))
    }

    @Synchronized
    fun subscriptionFailed(id: String, message: String) {
        val v = _vault.value
        save(v.copy(subscriptions = v.subscriptions.map { if (it.id == id) it.copy(error = message) else it }))
    }

    fun setTheme(mode: Int) {
        theme.value = mode
        Host.current.setSetting("theme", mode)
    }

    /** Profiles as JSON with passwords, keys, passphrases, V2Ray links and OpenVPN files removed. Keyhan licences are left out. */
    fun exportJson(): String = exportJson.encodeToString(
        ListSerializer(Profile.serializer()),
        profiles.filterNot { it.isKeyhan }.map { it.copy(password = "", privateKey = "", passphrase = "", xrayLink = "", vpnConfig = "", psk = "", serverPath = "", active = false, subId = "") },
    )

    /**
     * Adds every connection in [text]: Tunely links, V2Ray and WireGuard links, an .ovpn or WireGuard file, or an older JSON export.
     * Returns how many were added and how many lines could not be read.
     */
    @Synchronized
    fun importText(text: String): Pair<Int, Int> {
        if (text.trimStart().startsWith("[")) return importJson(text) to 0
        if (OvpnConfig.looksLikeConfig(text)) {
            val config = try {
                OvpnConfig.parse(text)
            } catch (_: VpnConfigException) {
                return 0 to 1
            }
            upsert(Profile(kind = Kind.OPENVPN, name = config.host, vpnConfig = text, username = config.username, password = config.password).at(config))
            return 1 to 0
        }
        if (WgConfig.looksLikeConfig(text)) {
            upsert(try {
                wireGuardProfile(text)
            } catch (_: VpnConfigException) {
                return 0 to 1
            })
            return 1 to 0
        }
        val (list, bad) = ShareLinks.decodeAll(text)
        list.forEach { upsert(it) }
        return list.size to bad
    }

    @Synchronized
    fun importJson(text: String): Int {
        val list = json.decodeFromString(ListSerializer(Profile.serializer()), text)
        val existing = profiles.map { it.id }.toSet()
        list.forEach { p ->
            val fixed = if (p.id in existing) p.copy(id = newId()) else p
            upsert(fixed.copy(active = false))
        }
        return list.size
    }
}
