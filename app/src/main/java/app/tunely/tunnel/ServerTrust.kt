package app.tunely.tunnel

import app.tunely.vpn.Socks5Client
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** The server's certificate isn't from an authority the phone knows, and the user hasn't accepted it. */
class UntrustedServerException(
    /** SHA-256 of the certificate, in lower case hex. */
    val fingerprint: String,
    val reason: String,
) : VpnConfigException("The server's certificate could not be verified: $reason. If you know this server, open this connection's settings and tap Test connection to accept it")

/**
 * TLS to VPN servers, many of which have a certificate they made themselves. The phone's own
 * authorities are asked first; otherwise the user may accept one certificate, the "pin".
 */
object ServerTrust {
    fun fingerprint(cert: X509Certificate): String =
        MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02x".format(it) }

    /** Starts TLS on [raw], a connection to [host]. Closes it on failure. */
    fun secure(raw: Socket, host: String, port: Int, pin: String, timeoutMs: Int): SSLSocket {
        val check = Check(host, pin)
        val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(check), SecureRandom()) }
        try {
            raw.soTimeout = timeoutMs
            val s = context.socketFactory.createSocket(raw, host, port, true) as SSLSocket
            s.startHandshake()
            s.soTimeout = 0
            return s
        } catch (e: Exception) {
            runCatching { raw.close() }
            throw check.problem ?: e
        }
    }

    /** Throws an [UntrustedServerException] unless [chain], the server's own certificate first, is for [host] or accepted. */
    fun verify(chain: Array<X509Certificate>, authType: String, host: String, pin: String) {
        val print = fingerprint(chain.firstOrNull() ?: throw CertificateException("no certificate"))
        if (pin.isNotEmpty() && print == pin) return
        val known = try {
            platform.checkServerTrusted(chain, authType)
            true
        } catch (_: CertificateException) {
            false
        }
        if (known && names(chain[0], host)) return
        throw UntrustedServerException(print, when {
            pin.isNotEmpty() -> "it is not the one you accepted before"
            known -> "it is not for $host"
            else -> "it is not from a known authority"
        })
    }

    private class Check(private val host: String, private val pin: String) : X509TrustManager {
        var problem: VpnConfigException? = null

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = try {
            verify(chain, authType, host, pin)
        } catch (e: UntrustedServerException) {
            problem = e
            throw CertificateException(e.reason)
        }

        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = throw CertificateException()
        override fun getAcceptedIssuers(): Array<X509Certificate> = platform.acceptedIssuers
    }

    private val platform: X509TrustManager by lazy {
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).run {
            init(null as KeyStore?)
            trustManagers.filterIsInstance<X509TrustManager>().first()
        }
    }

    /** True if [cert] is for [host]: one of its alternative names, where "*" stands for one label. */
    internal fun names(cert: X509Certificate, host: String): Boolean {
        val alternatives = cert.subjectAlternativeNames.orEmpty()
        if (Socks5Client.isIpLiteral(host)) {
            val ip = InetAddress.getByName(host)
            return alternatives.any { it[0] == 7 && runCatching { InetAddress.getByName(it[1] as String) == ip }.getOrDefault(false) }
        }
        val name = host.trimEnd('.').lowercase()
        return alternatives.any { a -> a[0] == 2 && matches((a[1] as String).trimEnd('.').lowercase(), name) }
    }

    private fun matches(pattern: String, name: String): Boolean = when {
        !pattern.startsWith("*.") -> pattern == name
        pattern.count { it == '.' } < 2 -> false
        else -> name.substringAfter('.', "") == pattern.substring(2)
    }
}

/** Reads one line of an HTTP answer, without its end. */
internal fun java.io.InputStream.httpLine(): String {
    val line = StringBuilder()
    while (true) {
        val c = read()
        if (c < 0) throw IOException("The server closed the connection")
        if (c == '\n'.code) return line.toString().trimEnd('\r')
        line.append(c.toChar())
        if (line.length > 16_384) throw IOException("The server's answer is too long")
    }
}
