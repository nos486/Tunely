package app.tunely.anyconnect

import app.tunely.tunnel.Dialer
import app.tunely.tunnel.PacketClient
import app.tunely.tunnel.PacketPipe
import app.tunely.tunnel.ServerTrust
import app.tunely.tunnel.TunnelAddress
import app.tunely.tunnel.VpnConfigException
import app.tunely.tunnel.httpLine
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/** Where an AnyConnect server is: "vpn.example.com", "vpn.example.com:4443" or "https://vpn.example.com/group?secret". */
data class AnyConnectServer(val host: String, val port: Int, val path: String) {
    /** The way people write it. */
    override fun toString(): String = (if (':' in host) "[$host]" else host) + (if (port == 443) "" else ":$port") + (if (path == "/") "" else path)

    companion object {
        fun parse(text: String): AnyConnectServer {
            val t = text.trim()
            if (t.isEmpty()) throw VpnConfigException("Enter the server's address")
            val u = try {
                URI(if ("://" in t) t else "https://$t")
            } catch (_: Exception) {
                throw VpnConfigException("The server's address is not valid")
            }
            if (!u.scheme.equals("https", true)) throw VpnConfigException("The server's address must start with https://")
            val host = u.host ?: throw VpnConfigException("The server's address is not valid")
            val path = u.rawPath.orEmpty().ifEmpty { "/" } + (u.rawQuery?.let { "?$it" } ?: "")
            return AnyConnectServer(host.trim('[', ']'), if (u.port == -1) 443 else u.port, path)
        }
    }
}

/**
 * A client for Cisco AnyConnect servers and ocserv: the sign-in is a few XML forms over HTTPS, and
 * then the same TLS connection carries IP packets. AnyConnect's second channel, over UDP (DTLS),
 * isn't used, so it works over anything that carries TCP.
 */
class AnyConnectClient(
    private val server: AnyConnectServer,
    private val username: String,
    private val password: String,
    /** The group to sign in to, or empty for the one the server suggests. */
    private val group: String,
    /** The certificate the user accepted, or empty. */
    private val pin: String,
    private val dialer: Dialer,
    /** Where the pass for a session is kept between connections, or null to always sign in. */
    private val sessionKey: String? = null,
    /** Asks the user, such as for a one-time code, and waits. Null if there is nobody to ask, or they cancelled. */
    private val ask: ((title: String, hint: String) -> String?)? = null,
    private val log: (String) -> Unit = {},
) : PacketClient {
    @Volatile private var closed = false
    @Volatile private var socket: SSLSocket? = null
    private lateinit var input: InputStream
    private lateinit var output: OutputStream
    private val threads = mutableListOf<Thread>()

    @Volatile private var failure: Exception? = null
    @Volatile private var heardAt = 0L
    @Volatile private var saidAt = 0L
    private var probedAt = 0L
    private var dpdMs = 0L
    private var keepAliveMs = 0L
    private var renewAt = Long.MAX_VALUE

    override fun connect(): TunnelAddress {
        // A pass from before spares a second sign-in, and with it another one-time code.
        val saved = sessionKey?.let { sessions[it] }
        if (saved != null) {
            open()
            tunnel(saved)?.let { return it }
            log("The session has ended. Signing in again")
            sessions.remove(sessionKey)
            socket?.close()
        }
        open()
        val cookie = signIn()
        val address = tunnel(cookie) ?: throw IOException("The server refused the session it had just given")
        if (sessionKey != null) sessions[sessionKey] = cookie
        return address
    }

    private fun open() {
        val raw = dialer.tcp(server.host, server.port, TIMEOUT_MS)
        val s = ServerTrust.secure(raw, server.host, server.port, pin, TIMEOUT_MS)
        socket = s
        if (closed) s.close()
        s.soTimeout = TIMEOUT_MS
        input = s.inputStream.buffered(1 shl 16)
        output = s.outputStream
    }

    // ---- HTTP ----

    private class Answer(val code: Int, val status: String, val headers: List<Pair<String, String>>, val body: String) {
        fun all(name: String) = headers.filter { it.first.equals(name, true) }.map { it.second }
        fun first(name: String) = all(name).firstOrNull()
    }

    private val cookies = LinkedHashMap<String, String>()

    private fun send(method: String, path: String, headers: List<String>, body: String?) {
        val host = (if (':' in server.host) "[${server.host}]" else server.host) + if (server.port == 443) "" else ":${server.port}"
        val lines = mutableListOf("$method $path HTTP/1.1", "Host: $host", "User-Agent: $AGENT")
        lines += headers
        if (cookies.isNotEmpty()) lines += "Cookie: " + cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        val bytes = body?.toByteArray()
        if (bytes != null) lines += "Content-Length: ${bytes.size}"
        output.write((lines.joinToString("\r\n") + "\r\n\r\n").toByteArray() + (bytes ?: ByteArray(0)))
        output.flush()
    }

    private fun answer(hasBody: Boolean): Answer {
        val first = input.httpLine().split(' ', limit = 3)
        val code = first.getOrNull(1)?.toIntOrNull()
        if (!first[0].startsWith("HTTP/") || code == null) throw IOException("This doesn't look like an AnyConnect or ocserv server")
        val headers = mutableListOf<Pair<String, String>>()
        while (true) {
            val l = input.httpLine()
            if (l.isEmpty()) break
            headers += l.substringBefore(':').trim() to l.substringAfter(':', "").trim()
            if (headers.size > 500) throw IOException("The server's answer is too long")
        }
        val a = Answer(code, first.getOrElse(2) { "" }, headers, "")
        a.all("Set-Cookie").forEach {
            val pair = it.substringBefore(';')
            val value = pair.substringAfter('=', "").trim()
            if (value.isEmpty()) cookies.remove(pair.substringBefore('=').trim()) else cookies[pair.substringBefore('=').trim()] = value
        }
        if (!hasBody) return a
        val body = when {
            a.first("Transfer-Encoding")?.contains("chunked", true) == true -> chunks()
            else -> {
                val n = a.first("Content-Length")?.toIntOrNull() ?: 0
                if (n !in 0..MAX_BODY) throw IOException("The server's answer is too long")
                ByteArray(n).also { DataInputStream(input).readFully(it) }
            }
        }
        return Answer(a.code, a.status, headers, body.decodeToString())
    }

    private fun chunks(): ByteArray {
        var all = ByteArray(0)
        while (true) {
            val n = input.httpLine().substringBefore(';').trim().toIntOrNull(16) ?: throw IOException("The server's answer is damaged")
            if (n < 0 || n > MAX_BODY - all.size) throw IOException("The server's answer is too long")
            all += ByteArray(n).also { DataInputStream(input).readFully(it) }
            input.httpLine()
            if (n == 0) return all
        }
    }

    // ---- The sign-in ----

    private fun config(type: String, inner: String): String =
        """<?xml version="1.0" encoding="UTF-8"?>
<config-auth client="vpn" type="$type"><version who="vpn">$VERSION</version><device-id>android</device-id>$inner</config-auth>"""

    private fun post(path: String, body: String): AuthForm {
        val headers = listOf(
            "Accept: */*", "Accept-Encoding: identity", "X-Transcend-Version: 1", "X-Aggregate-Auth: 1",
            "X-Support-HTTP-Auth: true", "Content-Type: application/x-www-form-urlencoded",
        )
        var to = path
        repeat(5) {
            send("POST", to, headers, body)
            val a = answer(true)
            when (a.code) {
                200 -> return AuthForm.parse(a.body)
                301, 302, 303, 307, 308 -> {
                    val next = URI("https://${server.host}:${server.port}$to").resolve(a.first("Location").orEmpty())
                    val port = if (next.port == -1) 443 else next.port
                    if (!next.host.equals(server.host, true) || port != server.port) {
                        throw VpnConfigException("The server sends you to ${next.host}. Enter that as the server's address")
                    }
                    to = next.rawPath.ifEmpty { "/" } + (next.rawQuery?.let { "?$it" } ?: "")
                    if (a.first("Connection").equals("close", true)) {
                        socket?.close()
                        open()
                    }
                }
                401, 403 -> throw VpnConfigException(
                    if (a.first("WWW-Authenticate") != null) "The server wants a secret in its address, like ${server.host}/?secret"
                    else "Login failed: check the username and password",
                )
                404 -> throw VpnConfigException("There is no AnyConnect or ocserv server at this address")
                else -> throw IOException("The server answered ${a.code} ${a.status}".trim())
            }
        }
        throw IOException("The server keeps sending us elsewhere")
    }

    /** Fills in forms until the server is satisfied. Returns the pass for the session. */
    private fun signIn(): String {
        cookies.clear()
        val port = if (server.port == 443) "" else ":${server.port}"
        val access = "<group-access>${AuthForm.escape("https://${server.host}$port${server.path}")}</group-access>"
        var form = post(server.path, config("init", access))
        var usernameSent = false
        var passwordSent = false
        var groupAsked = false
        repeat(MAX_FORMS) {
            if (form.complete || cookies["webvpn"] != null) {
                val token = form.token.ifEmpty { cookies["webvpn"].orEmpty() }
                if (token.isEmpty()) throw IOException("The server gave no session")
                return token
            }
            if (form.wantsHostScan) throw VpnConfigException("This server checks devices with a Cisco program (Host Scan), which Tunely doesn't support")
            if (form.refused && (usernameSent || passwordSent)) {
                throw VpnConfigException("Login failed: check the username and password" + (if (group.isEmpty()) "" else ", and the group") + form.error.ifEmpty { null }?.let { " ($it)" }.orEmpty())
            }
            if (form.fields.none { it.type in listOf("text", "password") } && form.groups.isEmpty()) {
                throw VpnConfigException(form.error.ifEmpty { form.message }.ifEmpty { "The server asks for something Tunely doesn't support, such as a certificate" }.take(300))
            }
            val chosen = when {
                form.groups.isEmpty() -> null
                group.isEmpty() -> form.suggestedGroup
                else -> form.groups.firstOrNull { it.first.equals(group, true) || it.second.equals(group, true) }?.first
                    ?: throw VpnConfigException("The server has no group \"$group\". It has: ${form.groups.joinToString(", ") { it.second }}")
            }
            if (chosen != null && chosen != form.suggestedGroup && !groupAsked) {
                // Each group may have a form of its own.
                groupAsked = true
                form = post(server.path, config("init", access + "<group-select>${AuthForm.escape(chosen)}</group-select>"))
                return@repeat
            }
            val answers = form.fields.filter { it.type in listOf("text", "password", "hidden") && it.name.isNotEmpty() }.joinToString("") { f ->
                val value = when {
                    f.type == "hidden" -> f.value
                    f.type == "text" && !usernameSent -> username.ifEmpty { throw VpnConfigException("This server needs a username and password") }.also { usernameSent = true }
                    f.type == "password" && !passwordSent -> password.ifEmpty { null }.also { passwordSent = true } ?: question(form, f)
                    else -> question(form, f)
                }
                val tag = f.name.filter { it.isLetterOrDigit() || it in "_-." }
                "<$tag>${AuthForm.escape(value)}</$tag>"
            }
            val select = chosen?.let { "<group-select>${AuthForm.escape(it)}</group-select>" }.orEmpty()
            form = post(form.action.takeIf { it.startsWith("/") } ?: "/", config("auth-reply", "${form.opaque}<auth>$answers</auth>$select"))
        }
        throw IOException("The sign-in never came to an end")
    }

    private fun question(form: AuthForm, field: AuthForm.Field): String {
        val label = field.label.trimEnd(':', ' ').ifEmpty { "One-time code" }
        val asker = ask ?: throw VpnConfigException("The server asks for \"$label\" when signing in, so it can only be connected, not tested")
        log("The server asks for \"$label\"")
        // The server may take its time too: a code can arrive by text message.
        return asker(label, form.message) ?: throw VpnConfigException("The sign-in was cancelled")
    }

    // ---- The tunnel ----

    /** Turns the connection into the tunnel. Null if the server doesn't know [token] any more. */
    private fun tunnel(token: String): TunnelAddress? {
        cookies.clear()
        cookies["webvpn"] = token
        send(
            "CONNECT", "/CSCOSSLC/tunnel",
            listOf("X-CSTP-Version: 1", "X-CSTP-Hostname: android", "X-CSTP-Base-MTU: 1500", "X-CSTP-MTU: $MTU", "X-CSTP-Address-Type: IPv4"),
            null,
        )
        val a = answer(false)
        if (a.code == 401 || a.code == 403) return null
        if (a.code != 200) throw IOException("The server refused the tunnel: ${a.first("X-Reason") ?: "${a.code} ${a.status}"}")
        val ip = a.all("X-CSTP-Address").firstOrNull { ':' !in it } ?: throw IOException("The server gave this phone no address")
        fun seconds(name: String) = a.first(name)?.toLongOrNull()?.takeIf { it > 0 }?.let { it * 1000 }
        val now = now()
        dpdMs = (seconds("X-CSTP-DPD") ?: MAX_SILENCE_MS).coerceAtMost(MAX_SILENCE_MS)
        keepAliveMs = seconds("X-CSTP-Keepalive") ?: 0
        if (a.first("X-CSTP-Rekey-Method") !in listOf(null, "none")) renewAt = seconds("X-CSTP-Rekey-Time")?.let { now + it } ?: Long.MAX_VALUE
        a.first("X-CSTP-Banner")?.takeIf { it.isNotBlank() }?.let { log("Server: ${it.take(200)}") }
        heardAt = now
        saidAt = now
        socket!!.soTimeout = 0
        log("Signed in")
        return TunnelAddress(ip, a.all("X-CSTP-DNS").filter { ':' !in it }.distinct(), a.first("X-CSTP-MTU")?.toIntOrNull() ?: MTU)
    }

    private fun write(type: Int, buf: ByteArray, at: Int, length: Int) {
        // "STF", 1, length (2), type, 0. The data has room for it in front.
        val h = at - HEAD
        MAGIC.copyInto(buf, h)
        buf[h + 4] = (length shr 8).toByte()
        buf[h + 5] = length.toByte()
        buf[h + 6] = type.toByte()
        buf[h + 7] = 0
        synchronized(threads) { output.write(buf, h, HEAD + length) }
        saidAt = now()
    }

    override fun start(pipe: PacketPipe) {
        launch("receive") {
            val din = DataInputStream(input)
            val head = ByteArray(HEAD)
            val buf = ByteArray(1 shl 16)
            while (!closed) {
                din.readFully(head)
                if (MAGIC.indices.any { head[it] != MAGIC[it] }) throw IOException("The server sent something that isn't AnyConnect")
                val n = head[4].toInt() and 0xFF shl 8 or (head[5].toInt() and 0xFF)
                din.readFully(buf, 0, n)
                heardAt = now()
                when (head[6].toInt()) {
                    DATA -> if (n in 20..2048) pipe.write(buf, 0, n)
                    PROBE -> {
                        val reply = ByteArray(HEAD + n)
                        buf.copyInto(reply, HEAD, 0, n)
                        write(PROBE_ANSWER, reply, HEAD, n)
                    }
                    DISCONNECT, TERMINATE -> {
                        sessionKey?.let { sessions.remove(it) }
                        val why = String(buf, 1.coerceAtMost(n), (n - 1).coerceIn(0, 200)).filter { it >= ' ' }
                        throw IOException("The server ended the session" + if (why.isBlank()) "" else " ($why)")
                    }
                }
            }
        }
        launch("send") {
            val buf = ByteArray(HEAD + 2048)
            while (!closed) {
                val n = pipe.read(buf, HEAD, 1000)
                if (n < 0) return@launch
                if (n > 0) write(DATA, buf, HEAD, n)
                upkeep()
            }
        }
    }

    /** At least once a second: shows that we are here, checks that the server is. */
    private fun upkeep() {
        val t = now()
        val silent = t - heardAt
        if (silent > dpdMs * 2 + 5000) throw IOException("The server has been silent for ${silent / 1000} s")
        if (silent > dpdMs && t - probedAt > dpdMs / 2) {
            probedAt = t
            write(PROBE, ByteArray(HEAD), HEAD, 0)
        }
        if (keepAliveMs > 0 && t - saidAt > keepAliveMs) write(KEEPALIVE, ByteArray(HEAD), HEAD, 0)
        // The pass is still good, so this takes a moment and asks nothing.
        if (t > renewAt) throw IOException("Time to renew the connection's keys")
    }

    private fun launch(name: String, body: () -> Unit) {
        synchronized(threads) {
            if (closed) return
            threads += thread(isDaemon = true, name = "anyconnect-$name") {
                try {
                    body()
                } catch (e: Exception) {
                    if (!closed && failure == null) {
                        failure = if (e is java.io.EOFException || e is java.net.SocketException || e is javax.net.ssl.SSLException) IOException("The server closed the connection", e) else e
                    }
                    runCatching { socket?.close() }
                }
            }
        }
    }

    override fun isAlive(): Boolean = !closed && failure == null
    override val problem: String? get() = failure?.message
    override val ended: Boolean get() = failure is VpnConfigException

    override fun close() {
        closed = true
        // Without a goodbye: the server keeps the session a while, for when this was only a change of network.
        runCatching { socket?.close() }
        val all = synchronized(threads) { threads.toList() }
        all.forEach { if (it !== Thread.currentThread()) runCatching { it.join(3000) } }
    }

    companion object {
        /** Only in memory: they are as good as a password for as long as they last. */
        private val sessions = ConcurrentHashMap<String, String>()

        private const val VERSION = "v9.12"
        private const val AGENT = "Open AnyConnect VPN Agent $VERSION"
        private const val TIMEOUT_MS = 20_000
        private const val MAX_BODY = 1 shl 20
        private const val MAX_FORMS = 12
        private const val MTU = 1400

        /** How long the server may be silent before it is asked whether it is still there. */
        private const val MAX_SILENCE_MS = 90_000L
        private const val HEAD = 8
        private val MAGIC = byteArrayOf('S'.code.toByte(), 'T'.code.toByte(), 'F'.code.toByte(), 1)

        private const val DATA = 0
        private const val PROBE = 3
        private const val PROBE_ANSWER = 4
        private const val DISCONNECT = 5
        private const val KEEPALIVE = 7
        private const val TERMINATE = 9

        private fun now(): Long = System.nanoTime() / 1_000_000
    }
}
