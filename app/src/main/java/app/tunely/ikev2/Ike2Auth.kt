package app.tunely.ikev2

import app.tunely.ipsec.hex
import app.tunely.ppp.MsChap
import app.tunely.tunnel.BadPacketException
import app.tunely.tunnel.Bytes
import app.tunely.tunnel.VpnConfigException
import app.tunely.tunnel.getByte
import java.security.MessageDigest
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PSSParameterSpec

/** The sign-in with a username and password inside IKEv2 (EAP): MS-CHAPv2, or MD5. */
internal class Eap(private val username: String, private val password: String) {
    /** What only the two of us know after MS-CHAPv2, or null. */
    var secret: ByteArray? = null
        private set
    private var expected: String? = null
    private var proven = false
    private var badPassword: String? = null

    /** The answer to [m], or null if it was the good news that we are in. */
    fun answer(m: ByteArray): ByteArray? {
        if (m.size < 4) throw BadPacketException("a damaged sign-in message")
        val id = m.getByte(1)
        when (m.getByte(0)) {
            3 -> return if (expected == null || proven) null else throw VpnConfigException("The server doesn't know your password, so it may not be the real one")
            4 -> throw VpnConfigException("Login failed: check the username and password" + badPassword?.let { " ($it)" }.orEmpty())
            1 -> Unit
            else -> throw BadPacketException("a damaged sign-in message")
        }
        if (m.size < 5) throw BadPacketException("a damaged sign-in message")
        val body = m.copyOfRange(5, m.size)
        val answer = when (val type = m.getByte(4)) {
            IDENTITY -> byteArrayOf(IDENTITY.toByte()) + username.toByteArray()
            NOTICE -> byteArrayOf(NOTICE.toByte())
            MD5 -> {
                val n = body.getByte(0)
                val hash = MessageDigest.getInstance("MD5").digest(byteArrayOf(id.toByte()) + password.toByteArray() + body.copyOfRange(1, 1 + n))
                Bytes().byte(MD5).byte(16).add(hash).done()
            }
            MSCHAP -> byteArrayOf(MSCHAP.toByte()) + msChap(body)
            else -> {
                // "Not that, but this": the server may have another way.
                if (type in listOf(6, 13)) throw VpnConfigException("The server wants a one-time code or a certificate, which Tunely doesn't support with IKEv2")
                byteArrayOf(3, MSCHAP.toByte())
            }
        }
        return Bytes().byte(2).byte(id).short(4 + answer.size).add(answer).done()
    }

    private fun msChap(b: ByteArray): ByteArray = when (b.getByte(0)) {
        1 -> {
            if (b.size < 21) throw BadPacketException("a damaged sign-in message")
            val ours = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val a = MsChap.answer(username, password, b.copyOfRange(5, 21), ours)
            expected = a.expected
            secret = a.key(server = false, sending = true) + a.key(server = false, sending = false) + ByteArray(32)
            val name = username.toByteArray()
            Bytes().byte(2).byte(b.getByte(1)).short(5 + 49 + name.size).byte(49).add(ours).add(ByteArray(8)).add(a.response).byte(0).add(name).done()
        }
        3 -> {
            proven = expected != null && b.decodeToString().contains(expected!!, ignoreCase = true)
            byteArrayOf(3)
        }
        4 -> {
            badPassword = when (Regex("E=(\\d+)").find(b.decodeToString())?.groupValues?.get(1)) {
                "647" -> "the account is disabled"
                "648" -> "the password has expired"
                "649" -> "the account may not dial in"
                else -> null
            }
            byteArrayOf(4)
        }
        else -> throw BadPacketException("a damaged sign-in message")
    }

    private companion object {
        const val IDENTITY = 1
        const val NOTICE = 2
        const val MD5 = 4
        const val MSCHAP = 26
    }
}

/** The server's proof, a signature with its certificate's key, over [data]. */
internal fun signedBy(key: PublicKey, method: Int, proof: ByteArray, data: ByteArray): Boolean {
    var signature = proof
    val verifier: Signature = when (method) {
        1 -> Signature.getInstance("SHA1withRSA")
        9 -> Signature.getInstance("SHA256withECDSA")
        10 -> Signature.getInstance("SHA384withECDSA")
        11 -> Signature.getInstance("SHA512withECDSA")
        14 -> {
            // RFC 7427: the way to sign comes along, as ASN.1.
            val n = proof.getByte(0)
            if (proof.size < 1 + n) return false
            val algorithm = proof.copyOfRange(1, 1 + n).hex()
            signature = proof.copyOfRange(1 + n, proof.size)
            when {
                RSA + "0b" in algorithm -> Signature.getInstance("SHA256withRSA")
                RSA + "0c" in algorithm -> Signature.getInstance("SHA384withRSA")
                RSA + "0d" in algorithm -> Signature.getInstance("SHA512withRSA")
                RSA + "05" in algorithm -> Signature.getInstance("SHA1withRSA")
                RSA + "0a" in algorithm -> {
                    val (hash, spec) = when {
                        SHA2 + "1" in algorithm -> "SHA-256" to MGF1ParameterSpec.SHA256
                        SHA2 + "2" in algorithm -> "SHA-384" to MGF1ParameterSpec.SHA384
                        SHA2 + "3" in algorithm -> "SHA-512" to MGF1ParameterSpec.SHA512
                        else -> return false
                    }
                    pss(hash).apply { setParameter(PSSParameterSpec(hash, "MGF1", spec, hash.takeLast(3).toInt() / 8, 1)) }
                }
                ECDSA + "02" in algorithm -> Signature.getInstance("SHA256withECDSA")
                ECDSA + "03" in algorithm -> Signature.getInstance("SHA384withECDSA")
                ECDSA + "04" in algorithm -> Signature.getInstance("SHA512withECDSA")
                else -> return false
            }
        }
        else -> return false
    }
    if (method in 9..11) signature = asn1(signature)
    return runCatching {
        verifier.initVerify(key)
        verifier.update(data)
        verifier.verify(signature)
    }.getOrDefault(false)
}

/** Android and other Javas have different names for it. */
private fun pss(hash: String): Signature = try {
    Signature.getInstance(hash.replace("-", "") + "withRSA/PSS")
} catch (_: Exception) {
    Signature.getInstance("RSASSA-PSS")
}

/** The two numbers of an ECDSA signature, one after the other, as Java wants them. */
private fun asn1(b: ByteArray): ByteArray {
    fun number(from: Int, to: Int): ByteArray = java.math.BigInteger(1, b.copyOfRange(from, to)).toByteArray().let { byteArrayOf(2, it.size.toByte()) + it }
    val body = number(0, b.size / 2) + number(b.size / 2, b.size)
    return (if (body.size < 128) byteArrayOf(0x30, body.size.toByte()) else byteArrayOf(0x30, 0x81.toByte(), body.size.toByte())) + body
}

private const val RSA = "2a864886f70d0101"
private const val SHA2 = "60864801650304020"
private const val ECDSA = "2a8648ce3d0403"
