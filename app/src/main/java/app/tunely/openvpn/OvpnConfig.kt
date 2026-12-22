package app.tunely.openvpn

import app.tunely.tunnel.VpnConfigException

/** One server to try. */
data class OvpnRemote(val host: String, val port: Int, val tcp: Boolean)

/** An .ovpn file, as far as Tunely uses it. */
data class OvpnConfig(
    val remotes: List<OvpnRemote>,
    val randomOrder: Boolean = false,
    /** The server's certificate authority (PEM), or empty when [fingerprints] are used. */
    val ca: String = "",
    val cert: String = "",
    val key: String = "",
    /** A PKCS#12 file in base64, instead of [ca], [cert] and [key]. */
    val pkcs12: String = "",
    /** SHA-256 of server certificates to trust, in lower case hex. */
    val fingerprints: List<String> = emptyList(),
    val needsLogin: Boolean = false,
    /** From an inline auth-user-pass block. */
    val username: String = "",
    val password: String = "",
    val wrap: Wrap = Wrap.NONE,
    val wrapKey: String = "",
    /** tls-auth: 0, 1, or -1 when both sides use the same keys. */
    val keyDirection: Int = -1,
    /** The data ciphers to offer, best first. */
    val dataCiphers: List<String> = DEFAULT_CIPHERS,
    /** The cipher for a server that doesn't choose one. */
    val fallbackCipher: String = "BF-CBC",
    val auth: String = "SHA1",
    val compression: Compression = Compression.NONE,
    val checkServerUsage: Boolean = false,
    /** verify-x509-name: the expected name and what it is compared to (subject, name, name-prefix). */
    val verifyName: Pair<String, String>? = null,
    val minTls: String = "1.2",
    val pingSeconds: Int = 0,
    val pingRestartSeconds: Int = 0,
    val renegotiateSeconds: Int = 3600,
    val mtu: Int = 1500,
    /** dhcp-option DNS in the file itself. */
    val dns: List<String> = emptyList(),
) {
    enum class Wrap { NONE, TLS_AUTH, TLS_CRYPT, TLS_CRYPT_V2 }

    /** How data packets are framed. Tunely never compresses what it sends, but the framing must match. */
    enum class Compression { NONE, LZO, SWAP, V2 }

    val host: String get() = remotes.first().host
    val port: Int get() = remotes.first().port

    /** The private key has a password of its own. Always asked for with PKCS#12, whose files mostly do. */
    val keyLocked: Boolean get() = pkcs12.isNotEmpty() || "ENCRYPTED" in key

    companion object {
        val DEFAULT_CIPHERS = listOf("AES-256-GCM", "AES-128-GCM", "CHACHA20-POLY1305")

        /** Options whose argument is a file, which has to be inside the .ovpn file here. */
        private val FILE_OPTIONS = setOf("ca", "cert", "key", "pkcs12", "tls-auth", "tls-crypt", "tls-crypt-v2", "auth-user-pass", "extra-certs")
        private val BINARY = setOf("pkcs12")

        /** Things that change what goes over the wire and that Tunely can't do. */
        private val UNSUPPORTED = mapOf(
            "secret" to "This file uses a static key instead of certificates, which Tunely doesn't support",
            "fragment" to "This file uses \"fragment\", which Tunely doesn't support",
            "static-challenge" to "This server asks for a one-time code at every sign-in, which Tunely doesn't support for OpenVPN yet",
        )

        fun looksLikeConfig(text: String): Boolean =
            lines(text).let { l -> l.any { it.name == "remote" } && l.any { it.name in setOf("client", "tls-client", "dev", "proto") } }

        /**
         * The files named in [text] that aren't inside it. They must be added with [inline]. A file with
         * the login isn't counted: that can be typed.
         */
        fun missingFiles(text: String): List<String> {
            val lines = lines(text)
            val inline = lines.filter { it.block != null }.map { it.name }.toSet()
            return lines.filter { it.block == null && it.name in FILE_OPTIONS && it.name != "auth-user-pass" && it.name !in inline }
                .mapNotNull { it.args.firstOrNull() }
                .filter { it != "[inline]" }
                .distinct()
        }

        /** Puts the contents of [files] (by name, without folders) into [text] in place of the lines naming them. */
        fun inline(text: String, files: Map<String, ByteArray>): String {
            var open: String? = null
            return text.lines().joinToString("\n") { raw ->
                val t = raw.trim()
                open?.let {
                    if (t == "</$it>") open = null
                    return@joinToString raw
                }
                blockName(t)?.let {
                    open = it
                    return@joinToString raw
                }
                val words = words(t)
                val name = words.firstOrNull()?.removePrefix("--") ?: return@joinToString raw
                val arg = words.getOrNull(1)
                if (name !in FILE_OPTIONS || arg == null) return@joinToString raw
                val bytes = files[baseName(arg)] ?: return@joinToString raw
                val body = if (name in BINARY) java.util.Base64.getMimeEncoder().encodeToString(bytes) else bytes.decodeToString().trim()
                val direction = words.getOrNull(2)?.takeIf { name == "tls-auth" }?.let { "key-direction $it\n" }.orEmpty()
                val login = if (name == "auth-user-pass") "auth-user-pass\n" else ""
                "$direction$login<$name>\n$body\n</$name>"
            }
        }

        fun baseName(path: String): String = path.substringAfterLast('/').substringAfterLast('\\')

        private class Line(val name: String, val args: List<String>, val block: String? = null)

        private fun blockName(t: String): String? =
            if (t.length > 2 && t.startsWith("<") && !t.startsWith("</") && t.endsWith(">")) t.substring(1, t.length - 1) else null

        private fun lines(text: String): List<Line> {
            val out = mutableListOf<Line>()
            val all = text.removePrefix("\uFEFF").lines()
            var i = 0
            while (i < all.size) {
                val t = all[i++].trim()
                if (t.isEmpty() || t[0] == '#' || t[0] == ';') continue
                val block = blockName(t)
                if (block != null) {
                    val body = StringBuilder()
                    while (i < all.size && all[i].trim() != "</$block>") body.append(all[i++]).append('\n')
                    i++
                    out += Line(block, emptyList(), body.toString())
                } else {
                    val w = words(t)
                    if (w.isNotEmpty()) out += Line(w[0].removePrefix("--"), w.drop(1))
                }
            }
            return out
        }

        /** Splits a line like OpenVPN does: quotes, backslashes, and comments after a space. */
        internal fun words(line: String): List<String> {
            val out = mutableListOf<String>()
            val cur = StringBuilder()
            var inWord = false
            var quote = ' '
            var i = 0
            while (i < line.length) {
                val c = line[i]
                when {
                    quote == '\'' -> if (c == '\'') quote = ' ' else cur.append(c)
                    c == '\\' && i + 1 < line.length -> { cur.append(line[++i]); inWord = true }
                    quote == '"' -> if (c == '"') quote = ' ' else cur.append(c)
                    c == '"' || c == '\'' -> { quote = c; inWord = true }
                    c.isWhitespace() -> if (inWord) { out += cur.toString(); cur.clear(); inWord = false }
                    (c == '#' || c == ';') && !inWord -> return out
                    else -> { cur.append(c); inWord = true }
                }
                i++
            }
            if (inWord) out += cur.toString()
            return out
        }

        private fun isTcp(proto: String): Boolean = proto.lowercase().startsWith("tcp")

        /** Reads [text]. Throws [VpnConfigException] with what the user can do about it. */
        fun parse(text: String): OvpnConfig {
            val lines = lines(text)
            if (lines.isEmpty()) throw VpnConfigException("Choose an .ovpn file")
            missingFiles(text).firstOrNull()?.let {
                throw VpnConfigException("This file needs ${baseName(it)} too. Choose both files together")
            }
            lines.firstNotNullOfOrNull { UNSUPPORTED[it.name] }?.let { throw VpnConfigException(it) }
            val dev = lines.lastOrNull { it.name == "dev-type" } ?: lines.lastOrNull { it.name == "dev" }
            if (dev?.args?.firstOrNull()?.startsWith("tap") == true) {
                throw VpnConfigException("This file uses a \"tap\" device, which Android doesn't support. Ask for a \"tun\" one")
            }

            fun last(name: String): Line? = lines.lastOrNull { it.name == name && it.block == null }
            fun arg(name: String): String? = last(name)?.args?.firstOrNull()
            fun has(name: String): Boolean = lines.any { it.name == name }
            fun body(name: String): String = lines.lastOrNull { it.name == name && it.block != null }?.block.orEmpty()

            val proto = arg("proto") ?: "udp"
            val port = arg("port")?.toIntOrNull() ?: arg("rport")?.toIntOrNull() ?: 1194
            fun remotes(from: List<Line>, proto: String, port: Int) = from.filter { it.name == "remote" && it.args.isNotEmpty() }.map {
                OvpnRemote(it.args[0], it.args.getOrNull(1)?.toIntOrNull() ?: port, isTcp(it.args.getOrNull(2) ?: proto))
            }
            val remotes = lines.flatMap { l ->
                if (l.name == "connection" && l.block != null) {
                    val inner = lines(l.block)
                    fun own(name: String) = inner.lastOrNull { it.name == name }?.args?.firstOrNull()
                    remotes(inner, own("proto") ?: proto, (own("port") ?: own("rport"))?.toIntOrNull() ?: port)
                } else remotes(listOf(l), proto, port)
            }.distinct()
            if (remotes.isEmpty()) throw VpnConfigException("The file names no server (no \"remote\" line)")
            if (remotes.any { it.port !in 1..65535 }) throw VpnConfigException("The file has a server port that isn't valid")

            val fingerprints = (body("peer-fingerprint").lines() + arg("peer-fingerprint").orEmpty())
                .map { it.replace(":", "").trim().lowercase() }.filter { it.length == 64 }
            val ca = body("ca")
            val pkcs12 = body("pkcs12").filterNot { it.isWhitespace() }
            if (ca.isBlank() && pkcs12.isEmpty() && fingerprints.isEmpty()) {
                throw VpnConfigException("The file has no server certificate (\"ca\"), so the server can't be checked")
            }

            val wrap = when {
                body("tls-crypt-v2").isNotBlank() -> Wrap.TLS_CRYPT_V2
                body("tls-crypt").isNotBlank() -> Wrap.TLS_CRYPT
                body("tls-auth").isNotBlank() -> Wrap.TLS_AUTH
                else -> Wrap.NONE
            }
            val login = body("auth-user-pass").lines()
            val cipher = arg("cipher")?.uppercase()
            val offered = (arg("data-ciphers") ?: arg("ncp-ciphers"))?.uppercase()?.split(':')
                ?.map { it.removePrefix("?") }?.filter { DataCipher.supported(it) }
            val keepalive = last("keepalive")?.args?.mapNotNull { it.toIntOrNull() }.orEmpty()
            val auth = (arg("auth") ?: "SHA1").uppercase()
            if (Digest.of(auth) == null) throw VpnConfigException("This file uses \"auth $auth\", which Tunely doesn't support")

            return OvpnConfig(
                remotes = remotes,
                randomOrder = has("remote-random"),
                ca = ca,
                cert = body("cert"),
                key = body("key"),
                pkcs12 = pkcs12,
                fingerprints = fingerprints,
                needsLogin = has("auth-user-pass"),
                username = login.getOrNull(0)?.trim().orEmpty(),
                password = login.getOrNull(1)?.trim().orEmpty(),
                wrap = wrap,
                wrapKey = when (wrap) {
                    Wrap.NONE -> ""
                    Wrap.TLS_AUTH -> body("tls-auth")
                    Wrap.TLS_CRYPT -> body("tls-crypt")
                    Wrap.TLS_CRYPT_V2 -> body("tls-crypt-v2")
                },
                keyDirection = arg("key-direction")?.toIntOrNull()?.takeIf { it in 0..1 } ?: -1,
                dataCiphers = ((offered?.ifEmpty { null } ?: DEFAULT_CIPHERS) + listOfNotNull(cipher?.takeIf { DataCipher.supported(it) })).distinct(),
                fallbackCipher = arg("data-ciphers-fallback")?.uppercase() ?: cipher ?: "BF-CBC",
                auth = auth,
                compression = compression(last("compress")?.args, last("comp-lzo") != null) ?: Compression.NONE,
                checkServerUsage = arg("remote-cert-tls") == "server" || arg("ns-cert-type") == "server",
                verifyName = last("verify-x509-name")?.args?.let { a -> a.getOrNull(0)?.let { it to (a.getOrNull(1) ?: "subject") } },
                minTls = arg("tls-version-min") ?: "1.2",
                pingSeconds = arg("ping")?.toIntOrNull() ?: keepalive.getOrNull(0) ?: 0,
                pingRestartSeconds = arg("ping-restart")?.toIntOrNull() ?: keepalive.getOrNull(1) ?: 0,
                renegotiateSeconds = arg("reneg-sec")?.toIntOrNull() ?: 3600,
                mtu = arg("tun-mtu")?.toIntOrNull()?.takeIf { it in 576..65535 } ?: 1500,
                dns = lines.filter { it.name == "dhcp-option" && it.args.getOrNull(0) == "DNS" }.mapNotNull { it.args.getOrNull(1) },
            )
        }

        /** The framing asked for by "compress [args]" or "comp-lzo", or null when neither is there. */
        internal fun compression(compress: List<String>?, compLzo: Boolean): Compression? = when {
            compress != null -> when (compress.firstOrNull()) {
                "lzo" -> Compression.LZO
                "stub-v2", "lz4-v2" -> Compression.V2
                "migrate" -> Compression.NONE
                else -> Compression.SWAP
            }
            compLzo -> Compression.LZO
            else -> null
        }
    }
}
