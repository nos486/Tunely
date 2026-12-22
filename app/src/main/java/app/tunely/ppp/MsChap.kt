package app.tunely.ppp

import app.tunely.tunnel.getInt
import org.bouncycastle.crypto.digests.MD4Digest
import org.bouncycastle.crypto.engines.DESEngine
import org.bouncycastle.crypto.params.KeyParameter
import java.security.MessageDigest

/** MS-CHAPv2 (RFC 2759): proves the password both ways, and gives keys to those who want them (RFC 3079). */
object MsChap {
    class Answer(
        /** 24 bytes that prove we know the password. */
        val response: ByteArray,
        /** What a server that knows it too says: "S=…". */
        val expected: String,
        private val hashHash: ByteArray,
    ) {
        /** The 128-bit key with which one side, the server or the client, sends or receives. */
        fun key(server: Boolean, sending: Boolean): ByteArray {
            val master = sha1(hashHash, response, "This is the MPPE Master Key".ascii()).copyOf(16)
            val magic = if (sending == server) TO_CLIENT else TO_SERVER
            return sha1(master, ByteArray(40), magic.ascii(), ByteArray(40) { 0xF2.toByte() }).copyOf(16)
        }
    }

    fun answer(user: String, password: String, serverChallenge: ByteArray, ownChallenge: ByteArray): Answer {
        // A Windows domain is part of the name, but not of what is hashed.
        val name = user.substringAfterLast('\\').toByteArray()
        val challenge = sha1(ownChallenge, serverChallenge, name).copyOf(8)
        val hash = md4(password.toByteArray(Charsets.UTF_16LE))
        val padded = hash.copyOf(21)
        val response = ByteArray(24)
        for (i in 0 until 3) des(padded.copyOfRange(i * 7, i * 7 + 7), challenge).copyInto(response, i * 8)
        val hashHash = md4(hash)
        val digest = sha1(hashHash, response, "Magic server to client signing constant".ascii())
        val proof = sha1(digest, challenge, "Pad to make it do more than one iteration".ascii())
        return Answer(response, "S=" + proof.joinToString("") { "%02X".format(it) }, hashHash)
    }

    private fun md4(b: ByteArray): ByteArray = MD4Digest().run {
        update(b, 0, b.size)
        ByteArray(16).also { doFinal(it, 0) }
    }

    /** DES with a key of 56 bits, which it wants spread over 8 bytes. */
    private fun des(key: ByteArray, block: ByteArray): ByteArray {
        val wide = ByteArray(8)
        val bits = (key.copyOf(8).getInt(0).toLong() shl 32) or (key.copyOf(8).getInt(4).toLong() and 0xFFFFFFFFL)
        for (i in 0 until 8) wide[i] = (bits ushr (57 - 7 * i) and 0x7F shl 1).toByte()
        return DESEngine().run {
            init(true, KeyParameter(wide))
            ByteArray(8).also { processBlock(block, 0, it, 0) }
        }
    }

    private fun sha1(vararg parts: ByteArray): ByteArray = MessageDigest.getInstance("SHA-1").run {
        parts.forEach { update(it) }
        digest()
    }

    private fun String.ascii() = toByteArray(Charsets.US_ASCII)

    private const val TO_CLIENT = "On the client side, this is the receive key; on the server side, it is the send key."
    private const val TO_SERVER = "On the client side, this is the send key; on the server side, it is the receive key."
}
