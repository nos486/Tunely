package app.tunely.keyhan

import app.tunely.data.KeyhanLogin
import app.tunely.data.KeyhanServer
import java.security.MessageDigest
import java.util.Base64

/**
 * Reads a Keyhan licence file (.usf, version 5): the part the library signs in with, and the
 * servers. Private: this file belongs to the Keyhan bundle, not to the public repository.
 */
class UsfReader : CredentialReader {

    override fun read(name: String, bytes: ByteArray): KeyhanCredential {
        if (bytes.size == V4_SIZE) throw KeyhanException("This is an old licence file (version 4), which Tunely can't read. Ask your company for a new one")
        if (bytes.size != SIZE) throw KeyhanException("This is not a Keyhan licence file")

        val header = bytes.copyOf(HEADER_SIZE)
        val sum = MessageDigest.getInstance("SHA-1").digest(header.copyOf(CHECKSUM))
        if (!sum.contentEquals(header.copyOfRange(CHECKSUM, HEADER_SIZE))) throw KeyhanException("This licence file is damaged, or not a Keyhan one")
        val seed = header[0].toInt()
        unmask(header, 1, seed)
        if (header[1] != 'V'.code.toByte() || header[2] != 'T'.code.toByte() || header[3].toInt() != 1) {
            throw KeyhanException("This is not a Keyhan licence file")
        }

        val serial = header.copyOfRange(36, 52)
        val salt = header.copyOfRange(52, 116)
        val auto = header[124]
        val pin = if (auto.toInt() == 1) header.copyOfRange(126, 126 + (header[125].toInt() and 0xFF).coerceAtMost(HEADER_SIZE - 126)) else ByteArray(0)
        val key = bytes.copyOfRange(HEADER_SIZE + 32, HEADER_SIZE + 64)

        val at = HEADER_SIZE + 64 + 43_200
        val free = bytes.copyOfRange(at, at + 1308)
        unmask(free, 0, seed + 43_776)
        val count = (free[1].toInt() and 0x78) shr 3
        val zone = zoneOf(free[ZONE])
        val servers = (0 until count.coerceAtMost(12)).mapNotNull { server(free, SERVERS + it * SERVER_SIZE, zone) }

        return KeyhanCredential(
            KeyhanLogin(
                fileName = name,
                module = 5,
                params = Base64.getEncoder().encodeToString(salt + key + serial + auto),
                userId = uint(free, ZONE + 33),
                servers = servers,
                random = free[ZONE].toInt() and 0x80 == 0,
                clientPort = ushort(free, 1209).takeIf { it != 0 } ?: 999,
            ),
            password = pin.decodeToString(),
        )
    }

    private fun server(b: ByteArray, at: Int, zone: Int): KeyhanServer? {
        val enabled = b[at].toInt() and 0x80 != 0
        if (!enabled || zoneOf(b[at]) != zone) return null
        val address = if (b[at + 40].toInt() == 0) (41..44).joinToString(".") { (b[at + it].toInt() and 0xFF).toString() }
        else text(b, at + 41, 32)
        return if (address.isBlank()) null else KeyhanServer(address, uint(b, at + 4), text(b, at + 8, 32))
    }

    private fun zoneOf(b: Byte) = (b.toInt() and 0x70) shr 4

    private fun unmask(b: ByteArray, from: Int, key: Int) {
        for (i in from until b.size) b[i] = (b[i].toInt() xor (key + i)).toByte()
    }

    private fun text(b: ByteArray, at: Int, max: Int): String {
        val end = (at until at + max).firstOrNull { b[it].toInt() == 0 } ?: (at + max)
        return b.copyOfRange(at, end).decodeToString().trim()
    }

    private fun ushort(b: ByteArray, at: Int) = (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)
    private fun uint(b: ByteArray, at: Int) = (ushort(b, at) or (ushort(b, at + 2) shl 16)).toLong() and 0xFFFFFFFFL

    private companion object {
        const val SIZE = 65_536
        const val V4_SIZE = 948
        const val HEADER_SIZE = 512
        const val CHECKSUM = 492
        const val ZONE = 8
        const val SERVERS = 248
        const val SERVER_SIZE = 80
    }
}
