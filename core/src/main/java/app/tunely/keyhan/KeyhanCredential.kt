package app.tunely.keyhan

import app.tunely.data.KeyhanLogin

/** What a licence file holds, as [CredentialReader] understood it. */
class KeyhanCredential(val login: KeyhanLogin, /** Set when the file carries its own password. */ val password: String = "")

/** Reads a licence file. Throws [KeyhanException] when it isn't one. */
fun interface CredentialReader {
    fun read(name: String, bytes: ByteArray): KeyhanCredential
}
