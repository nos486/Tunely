package app.tunely.openvpn

import app.tunely.tunnel.hmac
import app.tunely.tunnel.putInt
import app.tunely.tunnel.VpnConfigException
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.pkcs.EncryptedPrivateKeyInfo
import org.bouncycastle.asn1.pkcs.PBES2Parameters
import org.bouncycastle.asn1.pkcs.PBKDF2Params
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.bouncycastle.asn1.pkcs.RSAPrivateKey
import org.bouncycastle.asn1.sec.ECPrivateKey
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x500.style.BCStyle
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers
import org.bouncycastle.asn1.ASN1OctetString
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** The certificates of an .ovpn file, ready for TLS. */
class OvpnTls(private val config: OvpnConfig, passphrase: String) {
    private val context: SSLContext

    init {
        var ca = certificates(config.ca)
        var chain = certificates(config.cert)
        var key: PrivateKey? = null
        if (config.pkcs12.isNotEmpty()) {
            val store = try {
                KeyStore.getInstance("PKCS12").apply {
                    load(ByteArrayInputStream(Base64.getMimeDecoder().decode(config.pkcs12)), passphrase.toCharArray())
                }
            } catch (_: Exception) {
                throw VpnConfigException(if (passphrase.isEmpty()) "The certificate in this file needs its password" else "Wrong password for the certificate in this file")
            }
            val alias = store.aliases().toList().firstOrNull { store.isKeyEntry(it) }
                ?: throw VpnConfigException("The certificate in this file has no private key")
            key = store.getKey(alias, passphrase.toCharArray()) as PrivateKey
            chain = store.getCertificateChain(alias).map { it as X509Certificate }
            if (ca.isEmpty()) {
                ca = store.aliases().toList().filter { store.isCertificateEntry(it) }.map { store.getCertificate(it) as X509Certificate } + chain.drop(1)
            }
        } else if (config.key.isNotBlank()) {
            key = PrivateKeys.read(config.key, passphrase)
        }
        if (config.ca.isNotBlank() && ca.isEmpty()) throw VpnConfigException("The \"ca\" certificate in this file is damaged")
        if (ca.isEmpty() && config.fingerprints.isEmpty()) throw VpnConfigException("The file has no server certificate (\"ca\"), so the server can't be checked")
        if ((key == null) != chain.isEmpty()) throw VpnConfigException("The file has only one of \"cert\" and \"key\". It needs both")

        val keys = if (key == null) null else KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).run {
            val pass = CharArray(1) { 'x' }
            init(KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setKeyEntry("client", key, pass, chain.toTypedArray())
            }, pass)
            keyManagers
        }
        context = SSLContext.getInstance("TLS").apply { init(keys, arrayOf<TrustManager>(ServerCheck(config, ca)), SecureRandom()) }
    }

    fun engine(): SSLEngine = context.createSSLEngine().apply {
        useClientMode = true
        val all = listOf("TLSv1", "TLSv1.1", "TLSv1.2", "TLSv1.3")
        val from = all.indexOf("TLSv" + config.minTls.removeSuffix(".0")).takeIf { it >= 0 } ?: 2
        enabledProtocols = supportedProtocols.filter { all.indexOf(it) >= from }.toTypedArray()
    }

    private fun certificates(text: String): List<X509Certificate> {
        val factory = CertificateFactory.getInstance("X.509")
        return Regex("-----BEGIN (?:TRUSTED |X509 )?CERTIFICATE-----(.*?)-----END", RegexOption.DOT_MATCHES_ALL).findAll(text).mapNotNull {
            runCatching {
                factory.generateCertificate(ByteArrayInputStream(Base64.getMimeDecoder().decode(it.groupValues[1].trim()))) as X509Certificate
            }.getOrNull()
        }.toList()
    }
}

/** Checks the server's certificate as the file asks. The server's address plays no part, as in OpenVPN. */
private class ServerCheck(private val config: OvpnConfig, ca: List<X509Certificate>) : X509TrustManager {
    private val byAuthority: X509TrustManager? = if (ca.isEmpty()) null else {
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            ca.forEachIndexed { i, c -> setCertificateEntry("ca$i", c) }
        }
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).run {
            init(store)
            trustManagers.filterIsInstance<X509TrustManager>().first()
        }
    }

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val cert = chain.firstOrNull() ?: throw CertificateException("The server sent no certificate")
        if (config.fingerprints.isNotEmpty()) {
            val print = MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02x".format(it) }
            if (print !in config.fingerprints) throw CertificateException("The server's certificate is not the one in this file")
        }
        try {
            byAuthority?.checkServerTrusted(chain, authType)
        } catch (e: CertificateException) {
            throw CertificateException("it doesn't match the \"ca\" in this file, or has expired (${e.message})", e)
        }
        if (config.checkServerUsage && cert.extendedKeyUsage?.contains(SERVER_AUTH) != true) {
            throw CertificateException("The server's certificate is not one for a server")
        }
        config.verifyName?.let { (want, how) ->
            val name = X500Name.getInstance(cert.subjectX500Principal.encoded)
            val cn = name.getRDNs(BCStyle.CN).lastOrNull()?.first?.value?.toString().orEmpty()
            val ok = when (how) {
                "name" -> cn == want
                "name-prefix" -> cn.startsWith(want)
                else -> subject(name) == want
            }
            if (!ok) throw CertificateException("The server's certificate has another name: $cn")
        }
    }

    /** The subject the way OpenVPN writes it: "C=NL, O=Example, CN=server". */
    private fun subject(name: X500Name): String = name.rdNs.flatMap { it.typesAndValues.toList() }.joinToString(", ") {
        "${LABELS[it.type] ?: it.type.id}=${it.value}"
    }

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = throw CertificateException()
    override fun getAcceptedIssuers(): Array<X509Certificate> = byAuthority?.acceptedIssuers ?: emptyArray()

    private companion object {
        const val SERVER_AUTH = "1.3.6.1.5.5.7.3.1"
        val LABELS: Map<ASN1ObjectIdentifier, String> = mapOf(
            BCStyle.C to "C", BCStyle.ST to "ST", BCStyle.L to "L", BCStyle.O to "O", BCStyle.OU to "OU",
            BCStyle.CN to "CN", BCStyle.NAME to "name", BCStyle.EmailAddress to "emailAddress", BCStyle.SERIALNUMBER to "serialNumber",
        )
    }
}

/** Reads the PEM private keys that OpenSSL writes, with or without a passphrase. */
internal object PrivateKeys {
    fun read(text: String, passphrase: String): PrivateKey {
        val label = Regex("-----BEGIN ([A-Z0-9 ]*PRIVATE KEY)-----").find(text)?.groupValues?.get(1)
            ?: throw VpnConfigException("The private key in this file is damaged")
        val body = text.substringAfter("-----BEGIN $label-----").substringBefore("-----END")
        val encrypted = label == "ENCRYPTED PRIVATE KEY" || "DEK-Info:" in body
        if (encrypted && passphrase.isEmpty()) throw VpnConfigException("The private key in this file needs its password")
        return try {
            val raw = Base64.getMimeDecoder().decode(body.lines().filter { ':' !in it }.joinToString("\n").trim())
            val der = if ("DEK-Info:" in body) legacy(raw, body, passphrase) else raw
            val info = when (label) {
                "RSA PRIVATE KEY" -> PrivateKeyInfo(AlgorithmIdentifier(PKCSObjectIdentifiers.rsaEncryption, org.bouncycastle.asn1.DERNull.INSTANCE), RSAPrivateKey.getInstance(der))
                "EC PRIVATE KEY" -> ECPrivateKey.getInstance(der).let { PrivateKeyInfo(AlgorithmIdentifier(X9ObjectIdentifiers.id_ecPublicKey, it.parametersObject), it) }
                "ENCRYPTED PRIVATE KEY" -> pbes2(raw, passphrase)
                else -> PrivateKeyInfo.getInstance(der)
            }
            val algorithm = when (val oid = info.privateKeyAlgorithm.algorithm) {
                PKCSObjectIdentifiers.rsaEncryption -> "RSA"
                X9ObjectIdentifiers.id_ecPublicKey -> "EC"
                else -> oid.id
            }
            KeyFactory.getInstance(algorithm).generatePrivate(PKCS8EncodedKeySpec(info.encoded))
        } catch (e: VpnConfigException) {
            throw e
        } catch (_: Exception) {
            throw VpnConfigException(if (encrypted) "Wrong password for the private key in this file" else "The private key in this file could not be read")
        }
    }

    /** OpenSSL's old format: "DEK-Info: AES-256-CBC,<iv>", with a key made by MD5. */
    private fun legacy(data: ByteArray, body: String, passphrase: String): ByteArray {
        val (name, ivHex) = body.lines().first { it.startsWith("DEK-Info:") }.substringAfter(':').trim().split(',')
        val iv = ivHex.trim().chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val (algorithm, size) = when (name) {
            "AES-128-CBC" -> "AES" to 16
            "AES-192-CBC" -> "AES" to 24
            "AES-256-CBC" -> "AES" to 32
            "DES-EDE3-CBC" -> "DESede" to 24
            else -> throw VpnConfigException("The private key in this file is encrypted with $name, which Tunely doesn't support")
        }
        val md5 = MessageDigest.getInstance("MD5")
        var key = ByteArray(0)
        var last = ByteArray(0)
        while (key.size < size) {
            md5.update(last)
            md5.update(passphrase.toByteArray())
            last = md5.digest(iv.copyOf(8))
            key += last
        }
        return decrypt(algorithm, key.copyOf(size), iv, data)
    }

    /** PKCS#8 with PBKDF2, which OpenSSL has written since version 1.1. */
    private fun pbes2(data: ByteArray, passphrase: String): PrivateKeyInfo {
        val info = EncryptedPrivateKeyInfo.getInstance(data)
        if (info.encryptionAlgorithm.algorithm != PKCSObjectIdentifiers.id_PBES2) {
            throw VpnConfigException("The private key in this file is encrypted in an old way that Tunely doesn't support")
        }
        val params = PBES2Parameters.getInstance(info.encryptionAlgorithm.parameters)
        if (params.keyDerivationFunc.algorithm != PKCSObjectIdentifiers.id_PBKDF2) {
            throw VpnConfigException("The private key in this file is encrypted in a way that Tunely doesn't support")
        }
        val kdf = PBKDF2Params.getInstance(params.keyDerivationFunc.parameters)
        val (algorithm, size) = when (val oid = params.encryptionScheme.algorithm.id) {
            "2.16.840.1.101.3.4.1.2" -> "AES" to 16
            "2.16.840.1.101.3.4.1.22" -> "AES" to 24
            "2.16.840.1.101.3.4.1.42" -> "AES" to 32
            "1.2.840.113549.3.7" -> "DESede" to 24
            else -> throw VpnConfigException("The private key in this file is encrypted with $oid, which Tunely doesn't support")
        }
        val mac = when (val oid = kdf.prf.algorithm) {
            PKCSObjectIdentifiers.id_hmacWithSHA1 -> "HmacSHA1"
            PKCSObjectIdentifiers.id_hmacWithSHA256 -> "HmacSHA256"
            PKCSObjectIdentifiers.id_hmacWithSHA512 -> "HmacSHA512"
            else -> throw VpnConfigException("The private key in this file is encrypted with $oid, which Tunely doesn't support")
        }
        val key = pbkdf2(mac, passphrase.toByteArray(), kdf.salt, kdf.iterationCount.toInt(), size)
        val iv = ASN1OctetString.getInstance(params.encryptionScheme.parameters).octets
        return PrivateKeyInfo.getInstance(decrypt(algorithm, key, iv, info.encryptedData))
    }

    private fun pbkdf2(algorithm: String, password: ByteArray, salt: ByteArray, rounds: Int, size: Int): ByteArray {
        val mac = hmac(algorithm, password)
        var out = ByteArray(0)
        var n = 1
        while (out.size < size) {
            mac.update(salt)
            var u = mac.doFinal(ByteArray(4).also { it.putInt(0, n) })
            val block = u.copyOf()
            repeat(rounds - 1) {
                u = mac.doFinal(u)
                for (i in block.indices) block[i] = (block[i].toInt() xor u[i].toInt()).toByte()
            }
            out += block
            n++
        }
        return out.copyOf(size)
    }

    private fun decrypt(algorithm: String, key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray =
        Cipher.getInstance("$algorithm/CBC/PKCS5Padding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, algorithm), IvParameterSpec(iv))
            doFinal(data)
        }
}

/** TLS without a socket: bytes from the network go in, bytes for it and messages come out. */
internal class TlsPump(private val engine: SSLEngine, private val send: (ByteArray) -> Unit, private val message: (ByteArray) -> Unit) {
    private var input = ByteBuffer.allocate(engine.session.packetBufferSize * 2)
    private var plain = ByteBuffer.allocate(engine.session.applicationBufferSize + 1024)
    private var wire = ByteBuffer.allocate(engine.session.packetBufferSize)
    private val waiting = ArrayDeque<ByteBuffer>()
    var ready = false
        private set

    fun start() {
        engine.beginHandshake()
        run()
    }

    fun received(data: ByteArray) {
        if (input.remaining() < data.size) {
            input.flip()
            input = ByteBuffer.allocate(input.remaining() + data.size + engine.session.packetBufferSize).put(input)
        }
        input.put(data)
        run()
    }

    /** Sends [data] as one message, once the handshake is done. */
    fun write(data: ByteArray) {
        waiting += ByteBuffer.wrap(data)
        run()
    }

    private fun wrap(data: ByteBuffer): SSLEngineResult {
        while (true) {
            wire.clear()
            val r = engine.wrap(data, wire)
            if (r.status == SSLEngineResult.Status.BUFFER_OVERFLOW) {
                wire = ByteBuffer.allocate(maxOf(wire.capacity() * 2, engine.session.packetBufferSize))
                continue
            }
            wire.flip()
            if (wire.hasRemaining()) send(ByteArray(wire.remaining()).also { wire.get(it) })
            return r
        }
    }

    /** One record from [input]. False when it holds no whole one. */
    private fun unwrap(): Boolean {
        while (true) {
            input.flip()
            plain.clear()
            val r = try {
                engine.unwrap(input, plain)
            } finally {
                input.compact()
            }
            when (r.status) {
                SSLEngineResult.Status.BUFFER_OVERFLOW -> plain = ByteBuffer.allocate(maxOf(plain.capacity() * 2, engine.session.applicationBufferSize))
                SSLEngineResult.Status.BUFFER_UNDERFLOW, null -> return false
                else -> {
                    if (r.handshakeStatus == SSLEngineResult.HandshakeStatus.FINISHED) ready = true
                    plain.flip()
                    if (plain.hasRemaining()) {
                        ready = true
                        message(ByteArray(plain.remaining()).also { plain.get(it) })
                    }
                    return r.bytesConsumed() > 0 || r.bytesProduced() > 0
                }
            }
        }
    }

    private fun run() {
        while (true) {
            when (engine.handshakeStatus) {
                SSLEngineResult.HandshakeStatus.NEED_TASK -> while (true) (engine.delegatedTask ?: break).run()
                SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
                    val r = wrap(EMPTY.duplicate())
                    if (r.handshakeStatus == SSLEngineResult.HandshakeStatus.FINISHED) ready = true
                    if (r.status == SSLEngineResult.Status.CLOSED) return
                }
                else -> {
                    if (input.position() > 0 && unwrap()) continue
                    val hs = engine.handshakeStatus
                    if (hs != SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING) {
                        if (hs == SSLEngineResult.HandshakeStatus.NEED_UNWRAP) return
                        continue
                    }
                    if (!ready) ready = engine.session.isValid && engine.session.cipherSuite != "SSL_NULL_WITH_NULL_NULL"
                    if (!ready) return
                    val next = waiting.firstOrNull() ?: return
                    val r = wrap(next)
                    if (!next.hasRemaining()) waiting.removeFirst()
                    if (r.status == SSLEngineResult.Status.CLOSED) return
                }
            }
        }
    }

    fun close() {
        runCatching { engine.closeOutbound() }
    }

    private companion object {
        val EMPTY: ByteBuffer = ByteBuffer.allocate(0)
    }
}
