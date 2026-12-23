package app.tunely.data

import app.tunely.xray.XrayLinks
import java.util.Base64

/**
 * Reading V2Ray subscriptions. Pure functions, no network: [app.tunely.service.SubscriptionUpdater]
 * downloads, this reads what came back.
 *
 * A subscription is a list of share links, one per line, usually base64-encoded as a whole
 * (the format v2rayN, v2rayNG and most panels use).
 */
object Subscriptions {
    /** Usage and expiry from the `subscription-userinfo` header. */
    data class Usage(val upload: Long = 0, val download: Long = 0, val total: Long = 0, val expire: Long = 0)

    /** Every V2Ray server in [body], in order, without duplicates. Lines that aren't links are skipped. */
    fun parse(body: String): List<SubNode> {
        val text = body.trim().removePrefix("\uFEFF")
        val plain = if ("://" in text) text else decodeBase64(text) ?: text
        val seen = HashSet<String>()
        val out = mutableListOf<SubNode>()
        for (raw in plain.lines()) {
            val line = raw.trim()
            if (!XrayLinks.looksLikeLink(line) || !seen.add(line)) continue
            val node = runCatching { XrayLinks.parse(line) }.getOrNull() ?: continue
            out += SubNode(
                link = line,
                name = node.name.ifBlank { "${node.host}:${node.port}" }.take(80),
                protocol = node.protocol,
                host = node.host,
                port = node.port,
            )
        }
        return out
    }

    /** `upload=1; download=2; total=3; expire=4`. Missing or broken fields are 0. */
    fun parseUsage(header: String?): Usage {
        if (header.isNullOrBlank()) return Usage()
        val map = header.split(';', ',').associate { kv ->
            kv.substringBefore('=').trim().lowercase() to kv.substringAfter('=', "").trim()
        }
        fun n(k: String) = map[k]?.toBigDecimalOrNull()?.toLong()?.coerceAtLeast(0) ?: 0L
        return Usage(n("upload"), n("download"), n("total"), n("expire"))
    }

    /** The `profile-title` header: plain text, or `base64:...`. */
    fun parseTitle(header: String?): String {
        val h = header?.trim().orEmpty()
        if (h.startsWith("base64:", ignoreCase = true)) return decodeBase64(h.substring(7))?.trim().orEmpty()
        return h
    }

    /**
     * The server in [nodes] that a connection picked earlier (with link [link] and name [name])
     * now is. Panels often change a server's link (new port, new ID) but keep its name, so: the
     * same link, else the same name, else the same protocol, server and port.
     */
    fun match(link: String, name: String, nodes: List<SubNode>): SubNode? {
        nodes.firstOrNull { it.link == link }?.let { return it }
        if (name.isNotBlank()) nodes.filter { it.name == name }.singleOrNull()?.let { return it }
        val old = runCatching { XrayLinks.parse(link) }.getOrNull() ?: return null
        return nodes.filter { it.protocol == old.protocol && it.host == old.host && it.port == old.port }.singleOrNull()
    }

    /** True when [url] looks like a subscription address. */
    fun isUrl(url: String): Boolean {
        val u = url.trim()
        return (u.startsWith("https://", ignoreCase = true) || u.startsWith("http://", ignoreCase = true)) &&
            u.substringAfter("://").substringBefore('/').isNotBlank() && u.none { it.isWhitespace() }
    }

    private fun decodeBase64(s: String): String? = runCatching {
        val t = s.filterNot { it.isWhitespace() }
        val padded = t.trimEnd('=') + "=".repeat((4 - t.trimEnd('=').length % 4) % 4)
        val bytes = if ('-' in t || '_' in t) Base64.getUrlDecoder().decode(padded) else Base64.getDecoder().decode(padded)
        bytes.decodeToString()
    }.getOrNull()
}
