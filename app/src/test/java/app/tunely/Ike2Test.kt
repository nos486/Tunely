package app.tunely

import app.tunely.ikev2.Eap
import app.tunely.ikev2.Proposals
import app.tunely.ikev2.prfPlus
import app.tunely.ikev2.signedBy
import app.tunely.ipsec.hex
import app.tunely.ppp.MsChap
import app.tunely.tunnel.VpnConfigException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PSSParameterSpec

class Ike2Test {
    private fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    /** The same construction as HKDF-Expand, whose first test vector (RFC 5869) this is. */
    @Test
    fun stretchesKeys() {
        val key = bytes("077709362c2e32df0ddc3f0dc47bba6390b6c73bb50f9c3122ec844ad7c2b3e5")
        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            prfPlus("HmacSHA256", key, bytes("f0f1f2f3f4f5f6f7f8f9"), 42).hex(),
        )
    }

    @Test
    fun picksFromAnOffer() {
        val ours = Proposals.choose(Proposals.ike(), Proposals.IKE)!!
        assertEquals("HmacSHA256", ours.prf)
        assertEquals(14, ours.group)
        assertEquals(19, Proposals.choose(Proposals.ike(), Proposals.IKE, 19)!!.group)

        val spi = byteArrayOf(1, 2, 3, 4)
        val plain = Proposals.choose(Proposals.esp(spi), Proposals.ESP)!!
        assertEquals(0, plain.group)
        assertArrayEquals(spi, plain.spi)
        assertEquals(20, Proposals.choose(Proposals.esp(spi, 20), Proposals.ESP)!!.group)
        // An offer for ESP is none for IKE.
        assertNull(Proposals.choose(Proposals.esp(spi), Proposals.IKE))
    }

    private fun eap(code: Int, id: Int, body: ByteArray) = byteArrayOf(code.toByte(), id.toByte(), 0, (4 + body.size).toByte()) + body

    private fun signIn(eap: Eap, serverKnows: String): Eap {
        assertEquals("ali", eap.answer(eap(1, 1, byteArrayOf(1)))!!.copyOfRange(5, 8).decodeToString())
        // The server begins with a way we don't have, and is told which one we want.
        assertArrayEquals(byteArrayOf(2, 2, 0, 6, 3, 26), eap.answer(eap(1, 2, byteArrayOf(21, 0))))
        val challenge = ByteArray(16) { it.toByte() }
        val answer = eap.answer(eap(1, 3, byteArrayOf(26, 1, 7, 0, 26, 16) + challenge + "srv".toByteArray()))!!
        val right = MsChap.answer("ali", serverKnows, challenge, answer.copyOfRange(10, 26))
        assertEquals(right.response.hex(), answer.copyOfRange(34, 58).hex())
        val good = eap.answer(eap(1, 4, byteArrayOf(26, 3, 7, 0, 50) + "S=${right.expected.removePrefix("S=")} M=hi".toByteArray()))!!
        assertArrayEquals(byteArrayOf(2, 4, 0, 6, 26, 3), good)
        return eap
    }

    @Test
    fun signsInWithAPassword() {
        val eap = signIn(Eap("ali", "secret"), "secret")
        assertNull(eap.answer(eap(3, 4, ByteArray(0))))
        assertEquals(64, eap.secret!!.size)
    }

    @Test
    fun noticesAServerThatDoesNotKnowThePassword() {
        val eap = Eap("ali", "secret")
        eap.answer(eap(1, 3, byteArrayOf(26, 1, 7, 0, 26, 16) + ByteArray(16) + "srv".toByteArray()))
        eap.answer(eap(1, 4, byteArrayOf(26, 3, 7, 0, 50) + "S=0000".toByteArray()))
        assertThrows(VpnConfigException::class.java) { eap.answer(eap(3, 4, ByteArray(0))) }
        assertThrows(VpnConfigException::class.java) { Eap("ali", "secret").answer(eap(4, 1, ByteArray(0))) }
        // Success without any question is for servers that ask for nothing.
        assertNull(Eap("ali", "secret").answer(eap(3, 1, ByteArray(0))))
    }

    @Test
    fun checksTheServersSignature() {
        val data = "signed".toByteArray()
        val rsa = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val ec = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        fun tagged(algorithm: String, signature: ByteArray) = bytes(algorithm).let { byteArrayOf(it.size.toByte()) + it + signature }
        fun check(key: java.security.PublicKey, method: Int, proof: ByteArray) {
            assertTrue(signedBy(key, method, proof, data))
            assertFalse(signedBy(key, method, proof, "other".toByteArray()))
        }

        fun sign(name: String, key: java.security.PrivateKey) = Signature.getInstance(name).run { initSign(key); update(data); sign() }
        check(rsa.public, 1, sign("SHA1withRSA", rsa.private))
        check(rsa.public, 14, tagged("300d06092a864886f70d01010b0500", sign("SHA256withRSA", rsa.private)))
        check(ec.public, 14, tagged("300a06082a8648ce3d040302", sign("SHA256withECDSA", ec.private)))
        val pss = Signature.getInstance("RSASSA-PSS").run {
            setParameter(PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32, 1))
            initSign(rsa.private)
            update(data)
            sign()
        }
        check(rsa.public, 14, tagged("304106092a864886f70d01010a3034a00f300d06096086480165030402010500a11c301a06092a864886f70d010108300d06096086480165030402010500a203020120", pss))
        // Method 9 has the two numbers of the signature bare, one after the other.
        val der = sign("SHA256withECDSA", ec.private)
        val r = der.copyOfRange(4, 4 + der[3])
        val s = der.copyOfRange(6 + der[3], der.size)
        fun wide(b: ByteArray) = java.math.BigInteger(1, b).toByteArray().let { if (it.size > 32) it.copyOfRange(it.size - 32, it.size) else ByteArray(32 - it.size) + it }
        check(ec.public, 9, wide(r) + wide(s))
        assertFalse(signedBy(rsa.public, 9, ByteArray(64), data))
        assertFalse(signedBy(rsa.public, 14, ByteArray(3) { 50 }, data))
    }
}
