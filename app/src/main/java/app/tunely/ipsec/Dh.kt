package app.tunely.ipsec

import org.bouncycastle.crypto.agreement.DHStandardGroups
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.KeyAgreement

/** One Diffie-Hellman exchange, in a group by the number IKE gives it. */
abstract class Dh private constructor(val group: Int) {
    /** What the other side gets to see. */
    abstract val public: ByteArray
    abstract fun secret(theirs: ByteArray): ByteArray

    private class Modp(group: Int, private val p: BigInteger) : Dh(group) {
        private val size = p.bitLength() / 8
        // Twice the strength of the group is as good as a full-size one, and much faster on a phone.
        private val x = BigInteger(512, SecureRandom()).setBit(511)
        override val public = bytes(BigInteger.valueOf(2).modPow(x, p))

        override fun secret(theirs: ByteArray): ByteArray {
            val y = BigInteger(1, theirs)
            require(y > BigInteger.ONE && y < p - BigInteger.ONE) { "The server's key is not valid" }
            return bytes(y.modPow(x, p))
        }

        private fun bytes(v: BigInteger): ByteArray {
            val b = v.toByteArray()
            return ByteArray(size).also { if (b.size > size) b.copyInto(it, 0, b.size - size) else b.copyInto(it, size - b.size) }
        }
    }

    private class Ecp(group: Int, curve: String, private val size: Int) : Dh(group) {
        private val pair = KeyPairGenerator.getInstance("EC").run {
            initialize(ECGenParameterSpec(curve))
            generateKeyPair()
        }
        override val public = (pair.public as ECPublicKey).w.let { fixed(it.affineX) + fixed(it.affineY) }

        override fun secret(theirs: ByteArray): ByteArray {
            require(theirs.size == size * 2) { "The server's key is not valid" }
            val params = (pair.public as ECPublicKey).params
            val point = ECPoint(BigInteger(1, theirs.copyOf(size)), BigInteger(1, theirs.copyOfRange(size, size * 2)))
            require(onCurve(point, params)) { "The server's key is not valid" }
            return KeyAgreement.getInstance("ECDH").run {
                init(pair.private)
                doPhase(KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, params)), true)
                generateSecret()
            }
        }

        private fun onCurve(q: ECPoint, params: ECParameterSpec): Boolean {
            val p = (params.curve.field as ECFieldFp).p
            if (q.affineX >= p || q.affineY >= p) return false
            val right = (q.affineX.pow(3) + params.curve.a * q.affineX + params.curve.b).mod(p)
            return q.affineY.pow(2).mod(p) == right
        }

        private fun fixed(v: BigInteger): ByteArray {
            val b = v.toByteArray()
            return ByteArray(size).also { if (b.size > size) b.copyInto(it, 0, b.size - size) else b.copyInto(it, size - b.size) }
        }
    }

    companion object {
        fun of(group: Int): Dh? = when (group) {
            2 -> Modp(2, DHStandardGroups.rfc2409_1024.p)
            5 -> Modp(5, DHStandardGroups.rfc3526_1536.p)
            14 -> Modp(14, DHStandardGroups.rfc3526_2048.p)
            15 -> Modp(15, DHStandardGroups.rfc3526_3072.p)
            16 -> Modp(16, DHStandardGroups.rfc3526_4096.p)
            19 -> Ecp(19, "secp256r1", 32)
            20 -> Ecp(20, "secp384r1", 48)
            else -> null
        }
    }
}
