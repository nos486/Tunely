package app.tunely.service

import app.tunely.data.LogBus
import app.tunely.data.Store
import app.tunely.data.Subscriptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException

/**
 * Downloads V2Ray subscriptions. The request goes out like any app's: through the VPN when one
 * runs, directly otherwise.
 */
object SubscriptionUpdater {
    private const val MAX_BYTES = 4 * 1024 * 1024

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Ids of the subscriptions being downloaded now. */
    private val _updating = MutableStateFlow<Set<String>>(emptySet())
    val updating: StateFlow<Set<String>> = _updating

    fun updateAll() {
        Store.vault.value.subscriptions.forEach { update(it.id) }
    }

    fun update(id: String) {
        val sub = Store.subscription(id) ?: return
        var started = false
        _updating.update { if (id in it) it else { started = true; it + id } }
        if (!started) return
        scope.launch {
            try {
                val (body, usage, title) = download(sub.url)
                val nodes = Subscriptions.parse(body)
                if (nodes.isEmpty()) {
                    Store.subscriptionFailed(id, "No V2Ray servers in what the link returned")
                } else {
                    Store.applySubscription(id, nodes, usage, title)
                    LogBus.i(null, "Subscription ${sub.displayName}: ${nodes.size} server(s)")
                }
            } catch (e: Exception) {
                val msg = friendly(e)
                Store.subscriptionFailed(id, msg)
                LogBus.e(null, "Subscription ${sub.displayName}: $msg")
            } finally {
                _updating.update { it - id }
            }
        }
    }

    private fun download(url: String): Triple<String, Subscriptions.Usage, String> {
        var current = URL(url.trim())
        repeat(5) {
            val conn = current.openConnection() as HttpURLConnection
            conn.connectTimeout = 15_000
            conn.readTimeout = 20_000
            conn.instanceFollowRedirects = false
            // Many panels only send the plain link list to clients they know.
            conn.setRequestProperty("User-Agent", "v2rayNG/1.10.0")
            conn.setRequestProperty("Accept", "*/*")
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val next = conn.getHeaderField("Location") ?: throw IllegalStateException("The server redirected nowhere")
                    current = URL(current, next)
                    return@repeat
                }
                if (code !in 200..299) throw IllegalStateException("The server answered HTTP $code")
                val body = conn.inputStream.use { input ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        if (out.size() > MAX_BYTES) throw IllegalStateException("The subscription is too large")
                    }
                    out.toString(Charsets.UTF_8.name())
                }
                return Triple(
                    body,
                    Subscriptions.parseUsage(conn.getHeaderField("subscription-userinfo")),
                    Subscriptions.parseTitle(conn.getHeaderField("profile-title")),
                )
            } finally {
                conn.disconnect()
            }
        }
        throw IllegalStateException("Too many redirects")
    }

    private fun friendly(e: Exception): String = when (e) {
        is UnknownHostException -> "Could not find the server. Check the link or your connection"
        is SocketTimeoutException -> "The server took too long to answer"
        is java.net.MalformedURLException -> "This is not a valid link"
        is javax.net.ssl.SSLException -> "Secure connection failed: ${e.message?.take(80)}"
        else -> e.message?.take(120) ?: e.javaClass.simpleName
    }
}
