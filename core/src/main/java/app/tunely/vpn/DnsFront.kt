package app.tunely.vpn

import app.tunely.Background
import app.tunely.data.AppRoutes
import app.tunely.data.DnsRoute
import app.tunely.data.Filter
import app.tunely.data.Filters
import app.tunely.data.LogBus
import app.tunely.data.Net
import app.tunely.data.NetPin
import app.tunely.data.SiteRules
import app.tunely.data.Store
import app.tunely.geo.AdBlock
import app.tunely.geo.GeoRules
import app.tunely.geo.OwnRules
import app.tunely.service.OnNet
import app.tunely.service.TunnelHub
import app.tunely.service.TunnelStatus
import app.tunely.ssh.Socks5
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.BindException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * A SOCKS5 proxy on 127.0.0.1 that sits between the VPN engine and the connection's own proxy on
 * [upstreamPort], used when the global DNS server is on. DNS (anything to port 53, UDP or TCP) is
 * answered by [DnsResolver]; everything else is passed to the upstream proxy unchanged.
 *
 * UDP: hev asks for UDP ASSOCIATE; its datagrams come to a relay socket here. DNS ones are answered
 * here, the rest go to the upstream proxy's own UDP relay (Xray has one; Tunely's SSH proxy doesn't,
 * so with SSH other UDP is dropped, as it is without this front).
 *
 * The user's own rules ([OwnRules]) and those for sites ([GeoRules]) hold for all of it: a connection
 * may go straight out of the phone, or to the proxy of the connection its rule names.
 *
 * With [route], each connection can go to a different upstream proxy (on Android, AppRouter picks it). What goes to
 * a Keyhan connection is passed on as it is, DNS included ([keyhanAt]), unless one of the user's own rules is about it.
 *
 * With 0 for [upstreamPort] there is no connection, only the firewall: what [route] sends direct gets out, and
 * its names are looked up where it goes, unless [dnsHere].
 */
class DnsFront(
    private val upstreamPort: Int,
    /** The port to listen on, or 0 for any free one. */
    listenPort: Int = 0,
    /**
     * For a VPN engine that signs in with a name for the traffic of some apps, as the Mac's does: the way
     * of what comes under that name, or without one. Used instead of [route].
     */
    private val named: ((name: String?) -> Route)? = null,
    /** Where sites are said by name in the first message, for rules about a site that was asked for by address. */
    private val tlsPort: Int = 443,
    /** Without a connection: DNS is answered here all the same. */
    private val dnsHere: Boolean = false,
    /** Whether apps are told IPv6 addresses. */
    private val ipv6: () -> Boolean = { Net.ipv6 },
    /** Picks the proxy for the client on a given port when apps have connections of their own; 0 refuses it, unless a rule sends it elsewhere, and [BLOCKED] always. See also [CHOSEN], [ONLY_DNS] and [BY_TARGET]. */
    private val route: ((clientPort: Int) -> Route)? = null,
) {
    /**
     * The proxy on [port], or one of the cases below. With [net], the app may use that kind of network
     * only, whatever a rule says about where it goes; [port] is on it already, and [app] is the target
     * that was chosen for the app, if any. [pkg] is the app itself, if somebody looks at its requests ([Requests]).
     * With [only], the app never goes direct, whatever a rule says, except to the local network.
     */
    data class Route(val port: Int, val net: NetPin = NetPin.ANY, val app: String? = null, val pkg: String? = null, val only: Boolean = false)

    /** 127.0.0.1: hev and the proxies behind us use IPv4 loopback. */
    private val loopback: InetAddress = Socks5Client.LOCALHOST
    private val server = listen(listenPort)
    /** For questions to a DNS server. While it does not answer they pile up, and the newest are dropped: who asked asks again. */
    private val dnsPool = ThreadPoolExecutor(DNS_THREADS, DNS_THREADS, 30, TimeUnit.SECONDS, LinkedBlockingQueue(DNS_WAITING)) { r ->
        Thread(r, "dns-answer").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }

    val port: Int get() = server.localPort

    companion object {
        private const val BIND_MS = 3_000L

        /** One that was closed a moment ago may still hold its [port]: its thread lets go of that by itself. */
        private fun listen(port: Int): ServerSocket {
            val end = System.nanoTime() + BIND_MS * 1_000_000
            while (true) {
                try {
                    return ServerSocket(port, 128, Socks5Client.LOCALHOST)
                } catch (e: BindException) {
                    if (port == 0 || System.nanoTime() > end) throw e
                    Thread.sleep(20)
                }
            }
        }

        private const val FOUND_MS = 10 * 60_000L
        private const val FAILED_MS = 5_000L
        private const val LOOKUP_MS = 3_000L
        private const val HELLO_MS = 500
        private const val MAX_FOUND = 5_000
        private const val DNS_THREADS = 64
        private const val DNS_WAITING = 512
        /** With its header. The VPN's interface carries smaller ones, and there may be thousands of these buffers. */
        private const val MAX_DATAGRAM = 16 * 1024
        /** An association that only carried DNS ends this long after its last question. */
        private const val DNS_IDLE_MS = 60_000
        /** Places that one app's socket talks to at once, as far as they are noted. */
        private const val MAX_LIVES = 256
        /** From [route]: the app has no internet, whatever the rules say. */
        const val BLOCKED = -1
        /** From [route]: the usual proxy, which the user chose for this app, so "what no rule is about goes direct" does not hold for it. */
        const val CHOSEN = -2
        /** From [route]: nobody knows whose this is while only some apps have internet. It may ask for names, as Android does for all apps. */
        const val ONLY_DNS = -3
        /** From [named]: the proxy that [Route.app], a rule's target, stands for. The usual one if that is null. */
        const val BY_TARGET = -4
        /** As [Route.app], without a connection: goes direct, but not where a rule of the user's blocks it. */
        const val GUARDED = "guarded"
        /** Who connects to this port of the stand-in DNS server gets [CHECK_ANSWER] from here: so the way to here works. */
        const val CHECK_PORT = 9
        val CHECK_ANSWER = "Tunely".toByteArray()
        private val STAND_IN_DNS: ByteArray = InetAddress.getByName(VpnConfig.DNS_V4).address

        /**
         * The Keyhan connection behind the proxy on [port], or null if it is another kind. Keyhan
         * leads to a company network: everything its apps ask for goes there, with its own DNS, and
         * only the user's own rules change that, not the rules for sites or the shortcuts for the local network or Tunely's DNS server.
         */
        private fun keyhanAt(port: Int): TunnelStatus? =
            Store.keyhan?.let { TunnelHub.get(it.id) }?.takeIf { port > 0 && it.proxyPort == port }
    }

    fun start(): DnsFront {
        Background.serve(server, "dns-front", handle = ::handle)
        return this
    }

    fun close() {
        runCatching { server.close() }
        dnsPool.shutdownNow()
    }

    private class Request(val cmd: Int, val raw: ByteArray, val port: Int, val ipv6: Boolean, val host: String)

    /** DNS is answered here (not by the far end) only when a DNS route of our own is chosen. */
    private val ownDns: Boolean get() = if (upstreamPort == 0) dnsHere else Store.effectiveDns().route != DnsRoute.REMOTE

    private fun answer(query: ByteArray): ByteArray = DnsResolver.answer(query, connected = upstreamPort != 0, ipv6 = ipv6())

    /** Rule targets already mentioned in the log as not running. */
    private val warned = ConcurrentHashMap.newKeySet<String>()

    /**
     * The proxy for a rule's [target], when that isn't AppRoutes.DIRECT; [up] is where the traffic goes
     * without a rule, and [net] the network it may use. 0 refuses it: like an app's connection, a rule's never falls back to another.
     */
    private fun portOf(target: String?, up: Int, net: NetPin): Int {
        if (target == null || target == SiteRules.VPN) return up
        if (target == AppRoutes.BLOCK) return 0
        val profile = Store.vault.value.shownProfiles.firstOrNull { it.id == target } ?: return up
        val port = OnNet.portOf(target, net)
        if (port > 0) warned -= target
        else if (net == NetPin.ANY && warned.add(target)) LogBus.w(profile, "What a rule sends to this connection is blocked: it is not running")
        return port
    }

    /** Private addresses go to the local network; they only come here while Keyhan uses the VPN. */
    private fun isLocal(host: String): Boolean =
        Store.vault.value.bypassLan && Socks5Client.isIpLiteral(host) && !Net.isIpv6Literal(host) &&
            VpnConfig.isPrivate(InetAddress.getByName(host).address)

    /** Where something goes: a rule's target, or null for the usual way. [address]: what its name was found to be, if that decided. */
    private class Way(val target: String?, val address: String? = null)

    /**
     * Where [host], a name or an address, goes. [up] is the port of its usual proxy, and [keyhan] is set
     * when that is a Keyhan connection. [app] is [Route.app]. [named]: [host] is an address, and the
     * site's name is known and has no rule, so other sites that were at that address say nothing about it.
     * [only]: see [Route.only].
     */
    private fun wayOf(host: String, up: Int, keyhan: TunnelStatus?, app: String?, net: NetPin, only: Boolean, named: Boolean = false): Way {
        if (app == AppRoutes.DIRECT || app == AppRoutes.BLOCK) return Way(app)
        if (app == GUARDED) return guarded(host, net, named)
        val literal = Socks5Client.isIpLiteral(host)
        val own = OwnRules.now
        if (!own.isEmpty) {
            if (literal) own.ofAddress(InetAddress.getByName(host).address)?.let { return Way(allowed(it, only)) }
            else {
                own.ofName(host)?.let { return Way(allowed(it, only)) }
                if (own.hasRanges) addressOf(host, up, keyhan)?.let { ip ->
                    own.ofAddress(InetAddress.getByName(ip).address)?.let { return Way(allowed(it, only), ip) }
                }
            }
        }
        if (keyhan == null) {
            if (up != 0 && isLocal(host)) return Way(AppRoutes.DIRECT)
            GeoRules.targetOf(host, learned = !named)?.let { return Way(allowed(it, only)) }
        }
        // An app with a connection of its own was given that for everything.
        return Way(if (!only && app == null && (up == upstreamPort || net != NetPin.ANY) && Store.vault.value.restDirect) AppRoutes.DIRECT else null)
    }

    /** Direct, unless one of the user's rules blocks [host]. Its other rules wait for a connection. */
    private fun guarded(host: String, net: NetPin, named: Boolean): Way {
        val literal = Socks5Client.isIpLiteral(host)
        val own = OwnRules.now
        val byName = if (literal) null else own.ofName(host)
        val ip = if (literal) host else if (byName == null && own.hasRanges) directAddressOf(host, net) else null
        val target = byName ?: ip?.let { own.ofAddress(InetAddress.getByName(it).address) }
            ?: if (isLocal(host)) null else GeoRules.targetOf(host, learned = !named)
        return Way(if (target == AppRoutes.BLOCK) target else AppRoutes.DIRECT, ip.takeIf { !literal })
    }

    /** What is left of a rule's [target] for an app that may [only] use the VPN. Without a VPN for the others, the connections of rules don't run. */
    private fun allowed(target: String?, only: Boolean): String? =
        target.takeUnless { only && (it == AppRoutes.DIRECT || upstreamPort == 0 && it != AppRoutes.BLOCK) }

    /**
     * Where [filter] sends something of an app, or null if it leaves that to the rules: also without a
     * connection, when there is nothing to choose from. What has no internet at all is not sent anywhere.
     */
    private fun wayOf(filter: Filter?, app: String?, only: Boolean): Way? =
        if (filter?.routes != true || upstreamPort == 0 || app == AppRoutes.BLOCK) null else Way(allowed(filter.target, only)).takeIf { it.target != null }

    /** The proxy for the way that a filter chose. Other than for a rule, "the VPN" is never the app's own connection. */
    private fun portFor(filtered: String?, net: NetPin, up: Int): Int = when {
        filtered != SiteRules.VPN -> portOf(filtered, up, net)
        net == NetPin.ANY -> upstreamPort
        else -> Store.vault.value.chain.lastOrNull()?.let { OnNet.portOf(it.id, net) } ?: 0
    }

    /** Notes the way of [live]: what the filter, the rule or the app says ([target]), or whose proxy is on [port]. */
    private fun went(live: Requests.Live?, filter: Filter?, target: String?, app: String?, port: Int) {
        if (live == null) return
        live.rule = filter?.takeIf { it.routes && upstreamPort != 0 }?.target
        live.way = when {
            target == AppRoutes.DIRECT || target == null && app == AppRoutes.DIRECT || upstreamPort == 0 && port == 0 -> AppRoutes.DIRECT
            target != null && target != SiteRules.VPN -> target
            port == upstreamPort -> SiteRules.VPN
            // The copy of a connection that runs over another network goes by the same name.
            else -> TunnelHub.status.value.entries.firstOrNull { port > 0 && it.value.proxyPort == port }?.key?.substringBefore('@') ?: SiteRules.VPN
        }
    }

    private class Found(val answer: Future<String?>, val until: Long)

    /** Names looked up for [addressOf], by the proxy they were asked through. */
    private val found = ConcurrentHashMap<Pair<String, Int>, Found>()

    /**
     * An address of the site [name], for a rule about addresses: while names are looked up at the far
     * end, nothing else says what they are. Asked through the proxy on [up], so nobody outside sees it.
     * Null when there is no answer in time, and then only rules for names hold.
     */
    private fun addressOf(name: String, up: Int, keyhan: TunnelStatus?): String? {
        if (up == 0) return null
        val now = System.currentTimeMillis()
        if (found.size > MAX_FOUND) found.values.removeIf { it.until < now }
        val f = try {
            found.compute(name to up) { _, old ->
                old?.takeIf { it.until > now } ?: Found(
                    dnsPool.submit(Callable {
                        if (keyhan == null) DnsResolver.lookupThrough(name, up).first
                        else keyhan.dns.firstNotNullOfOrNull { DnsResolver.lookupAt("tcp://$it", name, up) }
                    }),
                    now + FOUND_MS,
                )
            }!!
        } catch (_: RejectedExecutionException) {
            return null
        }
        return try {
            f.answer.get(LOOKUP_MS, TimeUnit.MILLISECONDS)?.takeIf { ':' !in it }
        } catch (_: TimeoutException) {
            null
        } catch (_: ExecutionException) {
            // Not kept for long: the connection may just have been starting.
            found.replace(name to up, f, Found(f.answer, minOf(f.until, now + FAILED_MS)))
            null
        }
    }

    /** [req] to the IPv4 address [to] instead, such as Keyhan's own DNS server for the VPN's stand-in one. */
    private fun at(req: Request, to: String): Request {
        val a = InetAddress.getByName(to).address
        return Request(req.cmd, byteArrayOf(5, 1, 0, 1) + a + byteArrayOf((req.port shr 8).toByte(), req.port.toByte()), req.port, false, to)
    }

    /** The address that a direct connection to the site [name] goes to over [net], or null if it isn't found. */
    private fun directAddressOf(name: String, net: NetPin): String? = when (val via = Net.outside(net)) {
        0 -> runCatching { Net.resolve(name).hostAddress }.getOrNull()
        else -> addressOf(name, via.coerceAtLeast(0), null)
    }

    /** Connects to the target from the device itself, beside the VPN, and joins the streams. */
    private fun direct(client: Socket, req: Request, host: String, out: OutputStream, net: NetPin, live: Requests.Live?) {
        val s = try {
            Net.connect(host, req.port, 10_000, net)
        } catch (e: Exception) {
            live?.fail()
            runCatching { Socks5.reply(out, 5) }
            runCatching { client.close() }
            return
        }
        cutWith(live, s, client)
        Socks5.replySuccess(out)
        closing(s) {
            Background.start("dns-front-direct") {
                Socks5.pump(s.getInputStream(), out, live?.let { it::got })
                live?.end()
                runCatching { client.shutdownOutput() }
                runCatching { s.close(); client.close() }
            }
        }
        Socks5.pump(client.getInputStream(), s.getOutputStream(), live?.let { it::sent })
        runCatching { s.shutdownOutput() }
    }

    /** When the user blocks where [live] goes, both its sides end. */
    private fun cutWith(live: Requests.Live?, up: Socket, client: Socket) {
        live?.cut = {
            runCatching { up.close() }
            runCatching { client.close() }
        }
        // It may have been blocked while it was being opened.
        if (live?.blocked == true) live.cut?.invoke()
    }

    /** Runs [act], and closes [what] if that fails. */
    private fun closing(what: Closeable, act: () -> Unit) = try {
        act()
    } catch (e: Throwable) {
        runCatching { what.close() }
        throw e
    }

    private fun handle(client: Socket) {
        try {
            client.tcpNoDelay = true
            val input = DataInputStream(client.getInputStream())
            val out = client.getOutputStream()
            // Greeting: "no login", like the proxies behind us, or a name that says whose traffic it is.
            if (input.readUnsignedByte() != 5) return client.close()
            val methods = ByteArray(input.readUnsignedByte()).also { input.readFully(it) }
            val signsIn = named != null && 2.toByte() in methods
            out.write(byteArrayOf(5, if (signsIn) 2 else 0))
            out.flush()
            val name = if (signsIn) readName(input, out) else null
            val req = readRequest(input) ?: return client.close()
            val r = if (named != null) named.invoke(name) else route?.invoke(client.port) ?: Route(upstreamPort)
            var up = r.port
            var app = r.app
            val net = r.net
            val only = r.only
            val pkg = r.pkg
            // What is blocked by its target keeps the usual proxy, for questions to a DNS server that come with it.
            if (up == BY_TARGET) up = if (app == null || app == AppRoutes.DIRECT || app == AppRoutes.BLOCK || app == GUARDED) upstreamPort else portOf(app, upstreamPort, NetPin.ANY)
            if (up == CHOSEN || up == ONLY_DNS) {
                app = if (up == CHOSEN) SiteRules.VPN else AppRoutes.BLOCK
                up = upstreamPort
            }
            if (up == BLOCKED) return blocked(client, req, input, out, pkg)
            val keyhan = if (app == AppRoutes.DIRECT) null else keyhanAt(up)
            when {
                req.cmd == 1 && req.port == CHECK_PORT && req.host == VpnConfig.DNS_V4 -> {
                    Socks5.replySuccess(out)
                    out.write(CHECK_ANSWER)
                    client.close()
                }
                // Nothing else is there. Android tries whether it speaks DNS over TLS.
                req.cmd == 1 && req.port != 53 && req.host == VpnConfig.DNS_V4 -> refuse(client, out)
                req.cmd == 1 && req.ipv6 && !Net.ipv6 -> {
                    // IPv6 is off: refuse at once, so the app falls back to IPv4.
                    Socks5.reply(out, 2)
                    client.close()
                }
                req.cmd == 1 && keyhan != null -> {
                    val dns = keyhan.dns.firstOrNull()
                    when {
                        req.port != 53 || req.host != VpnConfig.DNS_V4 -> follow(client, req, out, up, keyhan, app, net, pkg, only)
                        dns != null -> passThrough(client, at(req, dns), up, null)
                        else -> tcpDns(client, input, out)
                    }
                }
                req.cmd == 1 && req.port == 53 && ownDns -> tcpDns(client, input, out)
                req.cmd == 1 -> follow(client, req, out, up, null, app, net, pkg, only)
                req.cmd == 3 -> if (up == 0 && app != AppRoutes.DIRECT && app != GUARDED && !(dnsHere && (app == null || app == AppRoutes.BLOCK))) refuse(client, out) else UdpRelay(client, input, out, up, keyhan, app, net, pkg, only = only).run()
                else -> {
                    Socks5.reply(out, 7)
                    client.close()
                }
            }
        } catch (_: Throwable) {
            // Also when the system has no more threads: this connection is lost, not the others.
            runCatching { client.close() }
        }
    }

    /** Refuses what an app without internet wants. If somebody looks, it is noted. */
    private fun blocked(client: Socket, req: Request, input: InputStream, out: OutputStream, pkg: String?) {
        if (pkg == null || !Store.vault.value.records(pkg)) return refuse(client, out)
        // Where a datagram goes is only known once it is here.
        if (req.cmd == 3) return UdpRelay(client, input, out, 0, null, AppRoutes.BLOCK, NetPin.ANY, pkg, offline = true).run()
        if (req.host != VpnConfig.DNS_V4) Requests.begin(pkg, true, req.host, req.port)?.refuse(Requests.Why.APP)
        refuse(client, out)
    }

    /** Why [app]'s traffic with the rule's target [way] gets nowhere. */
    private fun noted(live: Requests.Live?, app: String?, way: String?) {
        if (app == AppRoutes.BLOCK) live?.refuse(Requests.Why.APP)
        else if (way == AppRoutes.BLOCK) live?.refuse(Requests.Why.RULE)
        else live?.fail()
    }

    /** Sends a connection where the app's filters and the rules say. */
    private fun follow(client: Socket, req: Request, out: OutputStream, up: Int, keyhan: TunnelStatus?, app: String?, net: NetPin, pkg: String?, only: Boolean) {
        val live = Requests.begin(pkg, true, req.host, req.port)
        val filters = Filters.of(pkg)
        val literal = Socks5Client.isIpLiteral(req.host)
        val ip = req.host.takeIf { literal }
        val name = if (literal) Requests.nameAt(req.host) else req.host
        // Its first message tells the name better than an address does, which many sites may share.
        val waits = literal && req.port == tlsPort && filters?.needsName(ip, req.port, true) == true
        val looksUp = !literal && filters?.needsAddress(name, req.port, true) == true
        var filter = if (waits) null else filters?.find(name, ip, req.port)
        if (!looksUp && filter?.target == AppRoutes.BLOCK) {
            live?.refuse(Requests.Why.DENIED)
            return refuse(client, out)
        }
        // Where names are looked up here, an app knows an address instead of the name, and that one was counted.
        if (keyhan == null && app != AppRoutes.BLOCK && !literal && AdBlock.stops(req.host)) {
            live?.refuse(Requests.Why.AD)
            return refuse(client, out)
        }
        var filtered = wayOf(filter, app, only)
        var way = filtered ?: wayOf(req.host, up, keyhan, app, net, only)
        fun port() = if (way.target == AppRoutes.DIRECT) 0 else if (filtered != null) portFor(way.target, net, up) else portOf(way.target, up, net)
        var port = port()
        fun open() = port != 0 || way.target == AppRoutes.DIRECT
        val decided = app == AppRoutes.DIRECT || app == AppRoutes.BLOCK || keyhan != null
        val rules = !decided && filtered == null && Store.vault.value.hasRules
        // What is refused by its address is refused at once.
        if ((open() && (rules || !decided && AdBlock.on) || waits && app != AppRoutes.BLOCK) && req.port == tlsPort && literal)
            return byName(client, req, out, up, app, net, only, if (filtered != null) filter else null, way.target, rules, live, filters.takeIf { waits })
        if (!open()) {
            went(live, filter, way.target, app, port)
            noted(live, app, way.target)
            return refuse(client, out)
        }
        // What was looked up is also where it goes, so that no other address of the site gets around the user's list.
        val direct = way.target == AppRoutes.DIRECT
        val address = way.address ?: if (literal || !looksUp && !(direct && live != null)) null
            else if (direct) directAddressOf(req.host, net) else addressOf(req.host, port, keyhan)
        if (address != null) {
            live?.at(address)
            if (looksUp) filters.find(name, address, req.port).let { better ->
                if (better == filter) return@let
                filter = better
                filtered = wayOf(better, app, only)
                way = filtered ?: wayOf(req.host, up, keyhan, app, net, only)
                port = port()
            }
        }
        if (filter?.target == AppRoutes.BLOCK) {
            live?.refuse(Requests.Why.DENIED)
            return refuse(client, out)
        }
        went(live, filter, way.target, app, port)
        if (!open()) {
            noted(live, app, way.target)
            return refuse(client, out)
        }
        if (way.target == AppRoutes.DIRECT) direct(client, req, address ?: req.host, out, net, live)
        else passThrough(client, if (address != null && looksUp) at(req, address) else req, port, live)
    }

    /**
     * Sends a connection to an address where the rules say for the site's name, which its first message
     * tells. Browsers with a DNS server of their own, and phones with "Private DNS", look names up unseen.
     * Without [rules], only [filters] are about the name, if there are any, and it goes to [usual]: that is
     * what [chosen] says, if its address was enough for a filter.
     */
    private fun byName(client: Socket, req: Request, out: OutputStream, up: Int, app: String?, net: NetPin, only: Boolean, chosen: Filter?, usual: String?, rules: Boolean, live: Requests.Live?, filters: Filters?) {
        Socks5.replySuccess(out)
        val first = TlsHello.read(client, HELLO_MS)
        val name = TlsHello.serverName(first)
        val filter = chosen ?: filters?.find(name ?: Requests.nameAt(req.host), req.host, req.port)
        if (filter?.target == AppRoutes.BLOCK) {
            live?.sent(first, first.size)
            live?.refuse(Requests.Why.DENIED)
            runCatching { client.close() }
            return
        }
        // From an app with a DNS server of its own.
        if (name != null && keyhanAt(up) == null && AdBlock.stopsLate(name)) {
            live?.sent(first, first.size)
            live?.refuse(Requests.Why.AD)
            runCatching { client.close() }
            return
        }
        val address = InetAddress.getByName(req.host).address
        val own = OwnRules.now
        val ruled = if (rules) name?.let { own.ofName(it) ?: own.ofAddress(address) ?: GeoRules.targetOf(it) } else null
        val filtered = wayOf(filter, app, only)
        val target = if (filtered != null) filtered.target else if (!rules) usual else if (ruled != null) (if (app != GUARDED) allowed(ruled, only) else if (ruled == AppRoutes.BLOCK) ruled else AppRoutes.DIRECT) else wayOf(req.host, up, null, app, net, only, named = name != null).target
        // For what follows over UDP, which doesn't show the name.
        if (name != null) GeoRules.learn(name, listOf(req.host))
        val port = if (target == AppRoutes.DIRECT) 0 else if (filtered != null) portFor(target, net, up) else portOf(target, up, net)
        went(live, filter, target, app, port)
        val s = try {
            if (target == AppRoutes.DIRECT) Net.connect(req.host, req.port, 10_000, net)
            else {
                if (port == 0) throw IOException("refused")
                Socks5Client.connect(port, req.host, req.port, 30_000).apply { soTimeout = 0; tcpNoDelay = true }
            }
        } catch (e: Exception) {
            live?.sent(first, first.size)
            noted(live, app, target)
            runCatching { client.close() }
            return
        }
        cutWith(live, s, client)
        closing(s) {
            live?.sent(first, first.size)
            s.getOutputStream().write(first)
            s.getOutputStream().flush()
            Background.start("dns-front-name") {
                Socks5.pump(s.getInputStream(), out, live?.let { it::got })
                live?.end()
                runCatching { client.shutdownOutput() }
                runCatching { s.close(); client.close() }
            }
        }
        Socks5.pump(client.getInputStream(), s.getOutputStream(), live?.let { it::sent })
        runCatching { s.shutdownOutput() }
    }

    private fun refuse(client: Socket, out: OutputStream) {
        runCatching { Socks5.reply(out, 1) }
        runCatching { client.close() }
    }

    /** The name of a login (RFC 1929), which is always right: it is no secret. */
    private fun readName(input: DataInputStream, out: OutputStream): String {
        input.readUnsignedByte()
        val name = ByteArray(input.readUnsignedByte()).also { input.readFully(it) }
        input.readFully(ByteArray(input.readUnsignedByte()))
        out.write(byteArrayOf(1, 0))
        out.flush()
        return name.decodeToString()
    }

    private fun readRequest(input: DataInputStream): Request? {
        val buf = ByteArrayOutputStream()
        val head = ByteArray(4).also { input.readFully(it) }
        if (head[0].toInt() != 5) return null
        buf.write(head)
        val addrLen = when (head[3].toInt()) {
            1 -> 4
            4 -> 16
            3 -> input.readUnsignedByte().also { buf.write(it) }
            else -> return null
        }
        val rest = ByteArray(addrLen + 2).also { input.readFully(it) }
        buf.write(rest)
        val port = ((rest[addrLen].toInt() and 0xFF) shl 8) or (rest[addrLen + 1].toInt() and 0xFF)
        val host = when (head[3].toInt()) {
            3 -> String(rest, 0, addrLen, Charsets.US_ASCII)
            else -> InetAddress.getByAddress(rest.copyOf(addrLen)).hostAddress ?: ""
        }
        return Request(head[1].toInt(), buf.toByteArray(), port, head[3].toInt() == 4, host)
    }

    /** DNS over TCP to any address: length-prefixed messages, answered here. */
    private fun tcpDns(client: Socket, input: DataInputStream, out: OutputStream) {
        Socks5.replySuccess(out)
        try {
            while (true) {
                val len = input.readUnsignedShort()
                val q = ByteArray(len).also { input.readFully(it) }
                val a = answer(q)
                Requests.learn(q, a)
                out.write(byteArrayOf((a.size shr 8).toByte(), a.size.toByte()) + a)
                out.flush()
            }
        } catch (_: IOException) {
        } finally {
            runCatching { client.close() }
        }
    }

    /** Opens the same request on the upstream proxy and joins the two streams; its reply goes to the client. */
    private fun passThrough(client: Socket, req: Request, upstreamPort: Int, live: Requests.Live?) {
        val up = Socket()
        try {
            up.connect(InetSocketAddress(loopback, upstreamPort), 5_000)
            up.tcpNoDelay = true
            val uin = DataInputStream(up.getInputStream())
            val uout = up.getOutputStream()
            uout.write(byteArrayOf(5, 1, 0))
            uout.flush()
            if (uin.readUnsignedByte() != 5 || uin.readUnsignedByte() != 0) throw IOException("upstream refused")
            uout.write(req.raw)
            uout.flush()
        } catch (e: Exception) {
            live?.fail()
            runCatching { Socks5.reply(client.getOutputStream(), 1) }
            runCatching { up.close() }
            runCatching { client.close() }
            return
        }
        val cin = client.getInputStream()
        val cout = client.getOutputStream()
        cutWith(live, up, client)
        closing(up) {
            Background.start("dns-front-up") {
                // The proxy's reply is no part of what the site says.
                if (live != null) runCatching { if (!passReply(up.getInputStream(), cout)) live.fail() }
                Socks5.pump(up.getInputStream(), cout, live?.let { it::got })
                live?.end()
                runCatching { client.shutdownOutput() }
                runCatching { up.close(); client.close() }
            }
        }
        Socks5.pump(cin, up.getOutputStream(), live?.let { it::sent })
        runCatching { up.shutdownOutput() }
    }

    /** Hands a proxy's reply to a request on. False if it says no. */
    private fun passReply(from: InputStream, to: OutputStream): Boolean {
        val input = DataInputStream(from)
        val head = ByteArray(5).also { input.readFully(it) }
        val address = when (head[3].toInt()) {
            1 -> 4
            4 -> 16
            else -> 1 + (head[4].toInt() and 0xFF)
        }
        to.write(head + ByteArray(address + 1).also { input.readFully(it) })
        to.flush()
        return head[1].toInt() == 0
    }

    /** One UDP ASSOCIATE: lives as long as hev keeps its TCP control connection open. */
    private inner class UdpRelay(
        private val control: Socket,
        private val input: InputStream,
        private val out: OutputStream,
        private val upstreamPort: Int,
        private val keyhan: TunnelStatus?,
        private val app: String?,
        private val net: NetPin,
        private val pkg: String?,
        /** Nothing gets through, not even questions to a DNS server: it is only noted. */
        private val offline: Boolean = false,
        private val only: Boolean = false,
    ) {
        /** What is noted of each place that this goes to, by its host and port. Only while somebody looks at the app. */
        private val lives = object : LinkedHashMap<String, Spot>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Spot>): Boolean = (size > MAX_LIVES).also { if (it) eldest.value.live.end() }
        }
        private var filters: Filters? = null
        private val local = DatagramSocket(InetSocketAddress(loopback, 0))
        @Volatile private var clientAddr: SocketAddress? = null
        /** The relays in use, by their proxy's port: the usual one, and those of rules. */
        private val upstreams = ConcurrentHashMap<Int, Upstream>()
        @Volatile private var closed = false
        /** Keyhan's DNS server, which answers what apps send to the VPN's stand-in one. */
        private val keyhanDns: ByteArray? = keyhan?.dns?.firstOrNull()?.let { InetAddress.getByName(it).address }

        fun run() {
            local.soTimeout = DNS_IDLE_MS
            val p = local.localPort
            val a = loopback.address
            out.write(byteArrayOf(5, 0, 0, 1, a[0], a[1], a[2], a[3], (p shr 8).toByte(), p.toByte()))
            out.flush()
            closing({ close() }) { Background.start("dns-front-udp") { readClient() } }
            try {
                // The association ends when hev closes the control connection.
                while (input.read() >= 0) { /* nothing is sent on it */ }
            } catch (_: IOException) {
            }
            close()
        }

        private fun readClient() {
            val buf = ByteArray(MAX_DATAGRAM)
            try {
                while (!closed) {
                    val pkt = DatagramPacket(buf, buf.size)
                    try {
                        local.receive(pkt)
                    } catch (_: SocketTimeoutException) {
                        // Every DNS question may come with an association of its own, which nobody would end for minutes.
                        if (directUdp == null && upstreams.values.all { it.failed }) break
                        continue
                    }
                    if (clientAddr == null) clientAddr = pkt.socketAddress
                    val n = pkt.length
                    if (n < 10 || buf[2].toInt() != 0) continue // fragments are not supported
                    val headerLen = when (buf[3].toInt()) {
                        1 -> 10
                        4 -> if (Net.ipv6) 22 else continue // IPv6 off: dropped
                        3 -> 7 + (buf[4].toInt() and 0xFF)
                        else -> continue
                    }
                    if (n <= headerLen) continue
                    val dstPort = ((buf[headerLen - 2].toInt() and 0xFF) shl 8) or (buf[headerLen - 1].toInt() and 0xFF)
                    val dns = dstPort == 53 && ownDns
                    val toStandIn = dstPort == 53 && buf[3].toInt() == 1 && buf.copyOfRange(4, 8).contentEquals(STAND_IN_DNS)
                    if (offline && toStandIn) continue
                    if (keyhanDns != null && toStandIn) {
                        keyhanDns.copyInto(buf, 4)
                        forward(buf.copyOf(n), upstreamPort)
                    } else if (!offline && if (keyhan != null) toStandIn else dns) {
                        val header = buf.copyOfRange(0, headerLen)
                        val query = buf.copyOfRange(headerLen, n)
                        val to = pkt.socketAddress
                        try {
                            dnsPool.execute {
                                val answer = answer(query)
                                Requests.learn(query, answer)
                                if (answer.isNotEmpty()) send(header + answer, to)
                            }
                        } catch (_: RejectedExecutionException) {
                        }
                    } else {
                        val host = nameIn(buf) ?: InetAddress.getByAddress(addressIn(buf)).hostAddress ?: continue
                        val spot = spotOf(host, dstPort)
                        val live = spot?.live
                        if (live?.blocked == true) continue
                        // Not counted as an ad: the app tries it over TCP next.
                        if (keyhan == null && app != AppRoutes.BLOCK && nameIn(buf)?.let(AdBlock::blocks) == true) {
                            live?.refuse(Requests.Why.AD)
                            continue
                        }
                        var filtered = wayOf(spot?.filter, app, only)
                        var way = filtered ?: wayOf(host, upstreamPort, keyhan, app, net, only)
                        val outside = Net.outside(net)
                        fun port() = if (way.target == AppRoutes.DIRECT) outside else if (filtered != null) portFor(way.target, net, upstreamPort) else portOf(way.target, upstreamPort, net)
                        var port = port()
                        fun to() = if (way.target == AppRoutes.DIRECT && outside == 0) directAddress(spot?.address ?: way.address ?: host, dstPort) else null
                        var to = to()
                        if (spot != null && lookUp(spot, host, way.address ?: to?.address?.hostAddress, port)) {
                            filtered = wayOf(spot.filter, app, only)
                            way = filtered ?: wayOf(host, upstreamPort, keyhan, app, net, only)
                            port = port()
                            to = to()
                        }
                        if (spot?.filter?.target == AppRoutes.BLOCK) {
                            live?.refuse(Requests.Why.DENIED)
                            continue
                        }
                        went(live, spot?.filter, way.target, app, port)
                        if (to == null && port <= 0) {
                            // Also when the site's name wasn't found.
                            noted(live, app, way.target)
                            continue
                        }
                        live?.sent(buf, n - headerLen, headerLen)
                        if (to == null) forward(buf.copyOf(n), port)
                        else sendDirect(to, buf.copyOfRange(headerLen, n))
                    }
                }
            } catch (_: Throwable) {
            }
            close()
        }

        /** A place that this goes to, and the filter that is about it. */
        private inner class Spot(val live: Requests.Live) {
            var filter: Filter? = null
            /** What its name was found to be, once that was asked for. */
            var address: String? = null

            fun look() {
                filter = filters?.find(live.name, live.ip, live.port, tcp = false)
            }
        }

        /** What is noted about [host], and which filter is about it. Null if nobody looks. */
        private fun spotOf(host: String, port: Int): Spot? {
            if (pkg == null) return null
            val now = Filters.of(pkg)
            return synchronized(lives) {
                if (now !== filters) {
                    filters = now
                    // What was blocked may be allowed by now.
                    lives.values.removeIf { it.live.blocked }
                    lives.values.forEach { it.look() }
                }
                val key = "$host $port"
                lives[key] ?: Requests.begin(pkg, false, host, port)?.let { live -> Spot(live).also { lives[key] = it; it.look() } }
            }
        }

        /**
         * Finds out the address of the site [host], if a filter may be about it: [known], or what the proxy on
         * [port] says. True if another filter holds for it then.
         */
        private fun lookUp(spot: Spot, host: String, known: String?, port: Int): Boolean {
            if (spot.address != null || Socks5Client.isIpLiteral(host)) return false
            val needed = filters?.needsAddress(host, spot.live.port, tcp = false) == true
            val ip = known ?: (if (needed && port > 0) addressOf(host, port, keyhan) else null) ?: return false
            spot.address = ip
            spot.live.at(ip)
            val before = spot.filter
            if (needed) spot.look()
            return spot.filter != before
        }

        /** An answer of [n] bytes came, after the header at the start of [data]. */
        private fun answered(data: ByteArray, n: Int) {
            if (pkg == null || n < 10) return
            val header = when (data[3].toInt()) {
                1 -> 10
                4 -> 22
                3 -> 7 + (data[4].toInt() and 0xFF)
                else -> return
            }
            if (n < header) return
            val port = ((data[header - 2].toInt() and 0xFF) shl 8) or (data[header - 1].toInt() and 0xFF)
            val host = nameIn(data) ?: InetAddress.getByAddress(addressIn(data)).hostAddress
            // Asked for by name, it answers from an address that may be news to us.
            val live = synchronized(lives) { lives["$host $port"]?.live ?: lives.values.map { it.live }.let { all -> all.lastOrNull { it.port == port && it.ip == host } ?: all.lastOrNull { it.port == port && it.ip == null } } }
            live?.got(data, n - header, header)
        }

        /** The name in a datagram's header, or null when it has an address. */
        private fun nameIn(buf: ByteArray): String? =
            if (buf[3].toInt() == 3) String(buf, 5, buf[4].toInt() and 0xFF, Charsets.US_ASCII) else null

        private fun addressIn(buf: ByteArray): ByteArray = buf.copyOfRange(4, if (buf[3].toInt() == 1) 8 else 20)

        /** The address of a datagram that goes directly; null drops it, when its name can't be found. */
        private fun directAddress(host: String, port: Int): InetSocketAddress? = runCatching {
            InetSocketAddress(if (Socks5Client.isIpLiteral(host)) InetAddress.getByName(host) else Net.resolve(host), port)
        }.getOrNull()

        @Volatile private var directUdp: DatagramSocket? = null
        private val lock = ReentrantLock()

        /** Sends [payload] from the phone itself; answers come back to the client with their source in the header. */
        private fun sendDirect(to: InetSocketAddress, payload: ByteArray): Unit = lock.withLock {
            if (closed) return
            val sock = directUdp ?: DatagramSocket().also { s ->
                directUdp = s
                Background.start("dns-front-udp-direct") {
                    val buf = ByteArray(MAX_DATAGRAM)
                    try {
                        while (!closed) {
                            val pkt = DatagramPacket(buf, buf.size)
                            s.receive(pkt)
                            val from = pkt.address.address
                            val c = clientAddr ?: continue
                            val p = pkt.port
                            val head = byteArrayOf(0, 0, 0, if (from.size == 4) 1 else 4) + from + byteArrayOf((p shr 8).toByte(), p.toByte())
                            val data = head + buf.copyOf(pkt.length)
                            answered(data, data.size)
                            send(data, c)
                        }
                    } catch (_: Exception) {
                    }
                }
            }
            runCatching { sock.send(DatagramPacket(payload, payload.size, to)) }
        }

        private fun send(data: ByteArray, to: SocketAddress) {
            runCatching { local.send(DatagramPacket(data, data.size, to)) }
        }

        /** Sends a datagram, header and all, to the UDP relay of the proxy on [port]; 0 drops it. */
        private fun forward(data: ByteArray, port: Int) {
            if (port != 0 && !closed) upstreams.getOrPut(port) { Upstream(port) }.send(data)
        }

        /** One proxy's own UDP relay, set up when the first datagram goes there. */
        private inner class Upstream(private val port: Int) {
            private var control: Socket? = null
            private var udp: DatagramSocket? = null
            private var relay: SocketAddress? = null
            @Volatile var failed = false
                private set
            private val lock = ReentrantLock()

            fun send(data: ByteArray): Unit = lock.withLock {
                if (failed || closed) return
                if (udp == null) {
                    try {
                        open()
                        if (closed) close()
                    } catch (_: Throwable) {
                        failed = true
                        close()
                        return
                    }
                }
                runCatching { udp?.send(DatagramPacket(data, data.size, relay)) }
            }

            private fun open() {
                val s = Socket()
                control = s
                s.connect(InetSocketAddress(loopback, port), 5_000)
                s.soTimeout = 5_000
                val din = DataInputStream(s.getInputStream())
                val o = s.getOutputStream()
                o.write(byteArrayOf(5, 1, 0))
                o.flush()
                if (din.readUnsignedByte() != 5 || din.readUnsignedByte() != 0) { s.close(); throw IOException("refused") }
                o.write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0))
                o.flush()
                din.readUnsignedByte()
                val rep = din.readUnsignedByte()
                din.readUnsignedByte()
                val addr = when (din.readUnsignedByte()) {
                    1 -> ByteArray(4).also { din.readFully(it) }
                    4 -> ByteArray(16).also { din.readFully(it) }
                    else -> { s.close(); throw IOException("bad reply") }
                }
                val relayPort = din.readUnsignedShort()
                if (rep != 0) { s.close(); throw IOException("UDP refused") }
                val host = InetAddress.getByAddress(addr).let { if (it.isAnyLocalAddress) loopback else it }
                s.soTimeout = 0
                val u = DatagramSocket(InetSocketAddress(loopback, 0))
                udp = u
                relay = InetSocketAddress(host, relayPort)
                Background.start("dns-front-udp-up") { readBack(u) }
                Background.start("dns-front-udp-ctl") {
                    try {
                        while (s.getInputStream().read() >= 0) { /* upstream holds the association */ }
                    } catch (_: IOException) {
                    }
                    // The usual proxy ending it ends it for the app; a rule's one is opened again when needed.
                    if (port == upstreamPort) this@UdpRelay.close()
                    else {
                        upstreams.remove(port, this)
                        close()
                    }
                }
            }

            private fun readBack(u: DatagramSocket) {
                val buf = ByteArray(MAX_DATAGRAM)
                try {
                    while (!closed) {
                        val pkt = DatagramPacket(buf, buf.size)
                        u.receive(pkt)
                        val to = clientAddr ?: continue
                        // The app asked the stand-in DNS server, so that is who has to answer.
                        if (keyhanDns != null && pkt.length > 10 && buf[3].toInt() == 1 && buf[8].toInt() == 0 && buf[9].toInt() == 53 &&
                            buf.copyOfRange(4, 8).contentEquals(keyhanDns)
                        ) STAND_IN_DNS.copyInto(buf, 4)
                        answered(buf, pkt.length)
                        send(buf.copyOf(pkt.length), to)
                    }
                } catch (_: Exception) {
                }
            }

            fun close() {
                runCatching { udp?.close() }
                runCatching { control?.close() }
            }
        }

        fun close() {
            if (closed) return
            closed = true
            synchronized(lives) { lives.values.forEach { it.live.end() } }
            runCatching { local.close() }
            upstreams.values.forEach { it.close() }
            runCatching { directUdp?.close() }
            runCatching { control.close() }
        }
    }
}
