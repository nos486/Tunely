package app.tunely.xray

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.net.URLDecoder
import java.util.Base64

/** A share link that could not be read, with a reason the user can act on. */
class BadLinkException(message: String) : IllegalArgumentException(message)

/** One V2Ray/Xray server, read from a share link. */
data class XrayNode(
    /** vless, vmess, trojan, shadowsocks */
    val protocol: String,
    val name: String,
    val host: String,
    val port: Int,
    /** UUID for vless/vmess, password for trojan/shadowsocks. */
    val secret: String,
    /** vless: flow (xtls-rprx-vision) · vmess: security (auto, aes-128-gcm…) · ss: method */
    val flow: String = "",
    /** vless: encryption (normally "none") · vmess: alterId */
    val extra: String = "",
    /** tcp, ws, grpc, httpupgrade, xhttp, kcp */
    val network: String = "tcp",
    /** none, tls, reality */
    val security: String = "none",
    val sni: String = "",
    val fingerprint: String = "",
    val alpn: List<String> = emptyList(),
    val allowInsecure: Boolean = false,
    val path: String = "",
    val hostHeader: String = "",
    /** tcp: "http" for HTTP header camouflage · kcp: header type · grpc: "multi" for multiMode · xhttp: mode */
    val headerType: String = "",
    val realityPublicKey: String = "",
    val realityShortId: String = "",
    val realitySpiderX: String = "",
    val realityMldsa65Verify: String = "",
    /** grpc: serviceName · kcp: seed */
    val serviceName: String = "",
) {
    /**
     * The name of the transport if it runs over UDP (mKCP, QUIC, XHTTP on HTTP/3), else null.
     * UDP transports can't go through an SSH proxy, which carries TCP only.
     */
    fun udpTransport(): String? = when {
        network == "kcp" -> "mKCP"
        network == "quic" -> "QUIC"
        network == "xhttp" && alpn.any { it.equals("h3", ignoreCase = true) } -> "XHTTP over HTTP/3"
        else -> null
    }

    /**
     * Whether many programs' traffic can share a connection to the server (Xray's mux). Servers that
     * run Xray know it without a setting, others may not. The transports left out share by themselves,
     * and Vision does not allow it.
     */
    val canShare: Boolean
        get() = protocol != "shadowsocks" && network in listOf("tcp", "ws", "httpupgrade") && !(protocol == "vless" && flow.isNotBlank())

    /**
     * The same server dialed at [ip], still presenting its name in TLS (SNI) and in the HTTP Host
     * header, as Xray would have done from the name itself.
     */
    fun dialing(ip: String): XrayNode {
        if (ip == host) return this
        val name = host
        return copy(
            host = ip,
            sni = if (security == "none") sni else sni.ifBlank { hostHeader.substringBefore(',').ifBlank { name } },
            hostHeader = if (network in listOf("ws", "httpupgrade", "xhttp", "h2", "http")) hostHeader.ifBlank { name } else hostHeader,
        )
    }

    /** "VLESS · ws · tls" */
    fun summary(): String = buildList {
        add(protocol.uppercase().replace("SHADOWSOCKS", "Shadowsocks"))
        if (protocol != "shadowsocks") add(network)
        if (security != "none") add(security)
        if (flow.isNotBlank() && protocol == "vless") add(flow)
    }.joinToString(" · ")
}

object XrayLinks {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    val schemes = listOf("vless", "vmess", "trojan", "ss")

    fun looksLikeLink(text: String): Boolean {
        val t = text.trim()
        return schemes.any { t.startsWith("$it://", ignoreCase = true) }
    }

    /** Reads one share link. Throws [BadLinkException] with a plain reason if it can't. */
    fun parse(link: String): XrayNode {
        val text = link.trim()
        val scheme = text.substringBefore("://", "").lowercase()
        if (scheme.isEmpty()) throw BadLinkException("This is not a V2Ray link. It should start with vless://, vmess://, trojan:// or ss://")
        val node = when (scheme) {
            "vless" -> parseStandard(text, "vless")
            "trojan" -> parseStandard(text, "trojan")
            "vmess" -> parseVmess(text)
            "ss" -> parseShadowsocks(text)
            else -> throw BadLinkException("$scheme:// links are not supported yet. Use vless, vmess, trojan or ss")
        }
        if (node.host.isBlank()) throw BadLinkException("The link has no server address")
        if (node.port !in 1..65535) throw BadLinkException("The link has no valid port")
        if (node.secret.isBlank()) throw BadLinkException("The link has no user ID or password")
        return node
    }

    private class Parts(val user: String, val host: String, val port: Int, val query: Map<String, String>, val name: String)

    /** scheme://user@host:port?query#name, without java.net.URI, which rejects unescaped names. */
    private fun split(link: String): Parts {
        var rest = link.substringAfter("://")
        val name = if ('#' in rest) decode(rest.substringAfter('#')) else ""
        rest = rest.substringBefore('#')
        val query = if ('?' in rest) parseQuery(rest.substringAfter('?')) else emptyMap()
        rest = rest.substringBefore('?').trimEnd('/')
        val at = rest.lastIndexOf('@')
        val user = if (at >= 0) decode(rest.substring(0, at)) else ""
        val hostPort = if (at >= 0) rest.substring(at + 1) else rest
        val (host, port) = splitHostPort(hostPort)
        return Parts(user, host, port, query, name)
    }

    private fun splitHostPort(hp: String): Pair<String, Int> {
        if (hp.startsWith("[")) {
            val end = hp.indexOf(']')
            if (end < 0) throw BadLinkException("The server address in the link is broken")
            val host = hp.substring(1, end)
            val port = hp.substring(end + 1).removePrefix(":").toIntOrNull() ?: -1
            return host to port
        }
        val colon = hp.lastIndexOf(':')
        if (colon < 0) return hp to -1
        return hp.substring(0, colon) to (hp.substring(colon + 1).toIntOrNull() ?: -1)
    }

    private fun parseQuery(q: String): Map<String, String> =
        q.split('&').filter { it.isNotEmpty() }.associate { kv ->
            decode(kv.substringBefore('=')) to decode(kv.substringAfter('=', ""))
        }

    private fun decode(s: String): String = try {
        URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
    } catch (_: Exception) {
        s
    }

    private fun alpnList(s: String?): List<String> =
        s.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }

    private fun truthy(s: String?): Boolean = s == "1" || s.equals("true", ignoreCase = true)

    /** vless:// and trojan:// share the same layout (the de-facto standard used by Xray panels). */
    private fun parseStandard(link: String, protocol: String): XrayNode {
        val p = split(link)
        val q = p.query
        val network = (q["type"] ?: "tcp").lowercase().let { if (it == "splithttp") "xhttp" else it }
        val security = (q["security"] ?: if (protocol == "trojan") "tls" else "none").lowercase()
            .let { if (it == "xtls") "tls" else it }
        return XrayNode(
            protocol = protocol,
            name = p.name,
            host = p.host,
            port = p.port,
            secret = p.user,
            flow = q["flow"].orEmpty(),
            extra = if (protocol == "vless") q["encryption"]?.takeIf { it.isNotBlank() } ?: "none" else "",
            network = network,
            security = security,
            sni = q["sni"] ?: q["peer"] ?: "",
            fingerprint = q["fp"].orEmpty(),
            alpn = alpnList(q["alpn"]),
            allowInsecure = truthy(q["allowInsecure"]) || truthy(q["insecure"]),
            path = when (network) {
                "grpc" -> ""
                "kcp" -> ""
                else -> q["path"].orEmpty()
            },
            hostHeader = q["host"].orEmpty(),
            headerType = when (network) {
                "grpc" -> q["mode"].orEmpty()
                "xhttp" -> q["mode"].orEmpty()
                else -> q["headerType"].orEmpty()
            },
            realityPublicKey = q["pbk"].orEmpty(),
            realityShortId = q["sid"].orEmpty(),
            realitySpiderX = q["spx"].orEmpty(),
            realityMldsa65Verify = q["pqv"].orEmpty(),
            serviceName = when (network) {
                "grpc" -> q["serviceName"] ?: q["path"] ?: ""
                "kcp" -> q["seed"] ?: q["path"] ?: ""
                else -> ""
            },
        )
    }

    /** vmess://base64(JSON), the v2rayN format. */
    private fun parseVmess(link: String): XrayNode {
        val body = link.substringAfter("://").substringBefore('#').trim()
        val text = try {
            decodeBase64(body)
        } catch (_: Exception) {
            throw BadLinkException("This vmess link is damaged (it is not valid base64)")
        }
        val o = try {
            json.parseToJsonElement(text).jsonObject
        } catch (_: Exception) {
            throw BadLinkException("This vmess link is damaged (its content is not JSON)")
        }
        fun f(key: String): String = (o[key] as? JsonPrimitive)?.content?.trim().orEmpty()
        val network = f("net").lowercase().ifBlank { "tcp" }.let { if (it == "splithttp") "xhttp" else it }
        return XrayNode(
            protocol = "vmess",
            name = f("ps"),
            host = f("add"),
            port = f("port").toIntOrNull() ?: -1,
            secret = f("id"),
            flow = f("scy").ifBlank { "auto" },
            extra = f("aid").ifBlank { "0" },
            network = network,
            security = f("tls").lowercase().ifBlank { "none" },
            sni = f("sni"),
            fingerprint = f("fp"),
            alpn = alpnList(f("alpn")),
            allowInsecure = truthy(f("allowInsecure")),
            path = if (network == "grpc" || network == "kcp") "" else f("path"),
            hostHeader = f("host"),
            headerType = when (network) {
                "grpc", "xhttp" -> f("mode").ifBlank { if (f("type") == "multi") "multi" else "" }
                else -> f("type").let { if (it == "none") "" else it }
            },
            serviceName = if (network == "grpc" || network == "kcp") f("path") else "",
        )
    }

    /** ss://base64(method:password)@host:port#name (SIP002), or ss://base64(method:password@host:port)#name. */
    private fun parseShadowsocks(link: String): XrayNode {
        var body = link.substringAfter("://")
        val name = if ('#' in body) decode(body.substringAfter('#')) else ""
        body = body.substringBefore('#').substringBefore('?').trimEnd('/')
        val userInfo: String
        val hostPort: String
        if ('@' in body) {
            val raw = body.substring(0, body.lastIndexOf('@'))
            hostPort = body.substring(body.lastIndexOf('@') + 1)
            val plain = decode(raw)
            userInfo = if (':' in plain) plain else runCatching { decodeBase64(raw) }.getOrElse {
                throw BadLinkException("This ss link is damaged")
            }
        } else {
            val whole = runCatching { decodeBase64(body) }.getOrElse { throw BadLinkException("This ss link is damaged") }
            val at = whole.lastIndexOf('@')
            if (at < 0) throw BadLinkException("This ss link is damaged")
            userInfo = whole.substring(0, at)
            hostPort = whole.substring(at + 1)
        }
        val (host, port) = splitHostPort(hostPort)
        val method = userInfo.substringBefore(':')
        val password = userInfo.substringAfter(':', "")
        if (method.isBlank()) throw BadLinkException("The ss link has no encryption method")
        return XrayNode(
            protocol = "shadowsocks",
            name = name,
            host = host,
            port = port,
            secret = password,
            flow = method,
        )
    }

    private fun decodeBase64(s: String): String {
        val clean = s.trim().replace("\n", "").replace("\r", "")
        val padded = clean + "=".repeat((4 - clean.length % 4) % 4)
        val bytes = if ('-' in clean || '_' in clean) Base64.getUrlDecoder().decode(padded) else Base64.getDecoder().decode(padded)
        return bytes.decodeToString()
    }

    // ---- Xray config ----

    /**
     * The Xray outbound for [n], tagged [tag]. With [dialerProxy], it connects through that outbound.
     * [ipv4Only]: a server given by name is dialed on its IPv4 address (only without [dialerProxy]).
     */
    fun outbound(n: XrayNode, tag: String = "proxy", dialerProxy: String? = null, ipv4Only: Boolean = false, share: Boolean = false): JsonObject = buildJsonObject {
        put("tag", tag)
        put("protocol", n.protocol)
        putJsonObject("settings") {
            when (n.protocol) {
                "vless" -> putJsonArray("vnext") {
                    add(buildJsonObject {
                        put("address", n.host)
                        put("port", n.port)
                        putJsonArray("users") {
                            add(buildJsonObject {
                                put("id", n.secret)
                                put("encryption", n.extra.ifBlank { "none" })
                                if (n.flow.isNotBlank()) put("flow", n.flow)
                            })
                        }
                    })
                }
                "vmess" -> putJsonArray("vnext") {
                    add(buildJsonObject {
                        put("address", n.host)
                        put("port", n.port)
                        putJsonArray("users") {
                            add(buildJsonObject {
                                put("id", n.secret)
                                put("alterId", n.extra.toIntOrNull() ?: 0)
                                put("security", n.flow.ifBlank { "auto" })
                            })
                        }
                    })
                }
                "trojan" -> putJsonArray("servers") {
                    add(buildJsonObject {
                        put("address", n.host)
                        put("port", n.port)
                        put("password", n.secret)
                    })
                }
                "shadowsocks" -> putJsonArray("servers") {
                    add(buildJsonObject {
                        put("address", n.host)
                        put("port", n.port)
                        put("method", n.flow)
                        put("password", n.secret)
                    })
                }
            }
        }
        if (share && n.canShare) putJsonObject("mux") {
            put("enabled", true)
            put("concurrency", SHARED_BY)
            // Otherwise it refuses HTTP/3.
            put("xudpProxyUDP443", "allow")
        }
        val v4 = ipv4Only && dialerProxy == null
        if (n.protocol != "shadowsocks") {
            put("streamSettings", stream(n, dialerProxy, v4))
        } else if (dialerProxy != null || v4) {
            putJsonObject("streamSettings") { put("sockopt", sockopt(dialerProxy, v4)) }
        }
    }

    private fun sockopt(dialerProxy: String?, ipv4Only: Boolean): JsonObject = buildJsonObject {
        if (dialerProxy != null) put("dialerProxy", dialerProxy)
        if (ipv4Only) put("domainStrategy", "UseIPv4")
    }

    private fun stream(n: XrayNode, dialerProxy: String?, ipv4Only: Boolean = false): JsonObject = buildJsonObject {
        if (dialerProxy != null || ipv4Only) put("sockopt", sockopt(dialerProxy, ipv4Only))
        put("network", n.network)
        put("security", n.security)
        when (n.security) {
            "tls" -> putJsonObject("tlsSettings") {
                (n.sni.ifBlank { n.hostHeader.substringBefore(',') }).takeIf { it.isNotBlank() }?.let { put("serverName", it) }
                if (n.fingerprint.isNotBlank()) put("fingerprint", n.fingerprint)
                if (n.alpn.isNotEmpty()) put("alpn", strings(n.alpn))
                if (n.allowInsecure) put("allowInsecure", true)
            }
            "reality" -> putJsonObject("realitySettings") {
                if (n.sni.isNotBlank()) put("serverName", n.sni)
                put("fingerprint", n.fingerprint.ifBlank { "chrome" })
                put("publicKey", n.realityPublicKey)
                if (n.realityShortId.isNotBlank()) put("shortId", n.realityShortId)
                if (n.realitySpiderX.isNotBlank()) put("spiderX", n.realitySpiderX)
                if (n.realityMldsa65Verify.isNotBlank()) put("mldsa65Verify", n.realityMldsa65Verify)
            }
        }
        when (n.network) {
            "ws" -> putJsonObject("wsSettings") {
                put("path", n.path.ifBlank { "/" })
                if (n.hostHeader.isNotBlank()) put("host", n.hostHeader)
            }
            "httpupgrade" -> putJsonObject("httpupgradeSettings") {
                put("path", n.path.ifBlank { "/" })
                if (n.hostHeader.isNotBlank()) put("host", n.hostHeader)
            }
            "xhttp" -> putJsonObject("xhttpSettings") {
                put("path", n.path.ifBlank { "/" })
                if (n.hostHeader.isNotBlank()) put("host", n.hostHeader)
                put("mode", n.headerType.ifBlank { "auto" })
            }
            "grpc" -> putJsonObject("grpcSettings") {
                put("serviceName", n.serviceName)
                if (n.hostHeader.isNotBlank()) put("authority", n.hostHeader)
                if (n.headerType == "multi") put("multiMode", true)
            }
            "kcp" -> putJsonObject("kcpSettings") {
                if (n.headerType.isNotBlank()) putJsonObject("header") { put("type", n.headerType) }
                if (n.serviceName.isNotBlank()) put("seed", n.serviceName)
            }
            "tcp", "raw" -> if (n.headerType == "http") putJsonObject("tcpSettings") {
                putJsonObject("header") {
                    put("type", "http")
                    putJsonObject("request") {
                        put("path", strings(n.path.ifBlank { "/" }.split(',')))
                        if (n.hostHeader.isNotBlank()) {
                            putJsonObject("headers") { put("Host", strings(n.hostHeader.split(','))) }
                        }
                    }
                }
            }
        }
    }

    private fun strings(list: List<String>): JsonArray = buildJsonArray { list.forEach { add(JsonPrimitive(it.trim())) } }

    /** Tag of the SOCKS outbound that reaches the connection below this one in the chain. */
    const val SSH_TAG = "ssh"

    /** How many programs' connections one to the server carries, when they share. */
    private const val SHARED_BY = 16
    const val BLOCK_TAG = "block"

    /**
     * A whole Xray config: a SOCKS5 proxy (TCP and UDP) on 127.0.0.1:[socksPort] whose traffic
     * leaves through [node]. Traffic counters are on, so the outbound's bytes can be read.
     */
    fun config(node: XrayNode, socksPort: Int, logLevel: String = "warning"): String =
        config(listOf(node), socksPort, 0, logLevel)

    /**
     * Like the single-node config, but through a route: each node in [route] connects through the
     * one before it (Xray's dialerProxy), and the last one carries the traffic. With [viaSocksPort],
     * the first node connects through the SOCKS5 proxy on 127.0.0.1:[viaSocksPort], which is the
     * connection below this one in the running chain (SSH or V2Ray), so V2Ray works over SSH. Only TCP reaches the server that way, which is all VLESS,
     * VMess and Trojan need: they carry UDP inside their own stream. With [share], programs share a few
     * connections to the last node, if it can ([XrayNode.canShare]).
     */
    fun config(route: List<XrayNode>, socksPort: Int, viaSocksPort: Int, logLevel: String = "warning", ipv6: Boolean = true, share: Boolean = false): String {
        require(route.isNotEmpty())
        val root = buildJsonObject {
            putJsonObject("log") { put("loglevel", logLevel) }
            put("stats", JsonObject(emptyMap()))
            putJsonObject("policy") {
                putJsonObject("system") {
                    put("statsOutboundUplink", true)
                    put("statsOutboundDownlink", true)
                }
            }
            putJsonArray("inbounds") {
                add(buildJsonObject {
                    put("tag", "socks-in")
                    put("listen", "127.0.0.1")
                    put("port", socksPort)
                    put("protocol", "socks")
                    putJsonObject("settings") {
                        put("auth", "noauth")
                        put("udp", true)
                        put("ip", "127.0.0.1")
                    }
                })
            }
            putJsonArray("outbounds") {
                // The first outbound is the default route, so the last hop goes first.
                var previous: String? = if (viaSocksPort > 0) SSH_TAG else null
                val outs = route.mapIndexed { i, node ->
                    val tag = if (i == route.lastIndex) "proxy" else "hop${i + 1}"
                    outbound(node, tag, previous, ipv4Only = !ipv6, share = share && i == route.lastIndex).also { previous = tag }
                }
                outs.asReversed().forEach { add(it) }
                if (viaSocksPort > 0) add(buildJsonObject {
                    put("tag", SSH_TAG)
                    put("protocol", "socks")
                    putJsonObject("settings") {
                        putJsonArray("servers") {
                            add(buildJsonObject {
                                put("address", "127.0.0.1")
                                put("port", viaSocksPort)
                            })
                        }
                    }
                })
                add(buildJsonObject {
                    put("tag", "direct")
                    put("protocol", "freedom")
                })
                if (!ipv6) add(buildJsonObject {
                    put("tag", BLOCK_TAG)
                    put("protocol", "blackhole")
                })
            }
            // IPv6 off: traffic to an IPv6 address is dropped at once instead of going out.
            if (!ipv6) putJsonObject("routing") {
                putJsonArray("rules") {
                    add(buildJsonObject {
                        put("type", "field")
                        put("ip", strings(listOf("::/0")))
                        put("outboundTag", BLOCK_TAG)
                    })
                }
            }
        }
        return root.toString()
    }

    /** The config used for a one-off delay test: no inbound, only the outbounds. */
    fun probeConfig(node: XrayNode): String = probeConfig(listOf(node), 0)

    fun probeConfig(route: List<XrayNode>, viaSocksPort: Int): String = config(route, 0, viaSocksPort).let { text ->
        val o = json.parseToJsonElement(text).jsonObject
        JsonObject(o - "inbounds" + ("inbounds" to JsonArray(emptyList()))).toString()
    }

    /** Sums "proxy" uplink/downlink from libv2ray's "tag,direction,value;" stats text. */
    fun parseStats(text: String, tag: String = "proxy"): Pair<Long, Long> {
        var up = 0L
        var down = 0L
        text.split(';').forEach { item ->
            val parts = item.split(',')
            if (parts.size == 3 && parts[0] == tag) {
                val v = parts[2].toLongOrNull() ?: 0
                if (parts[1] == "uplink") up += v else if (parts[1] == "downlink") down += v
            }
        }
        return up to down
    }
}
