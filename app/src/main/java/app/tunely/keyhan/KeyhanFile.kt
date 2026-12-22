package app.tunely.keyhan

import android.content.Context
import app.tunely.BuildConfig
import app.tunely.data.KeyhanLogin

/** A problem only the user can fix: trying again by itself won't help. */
class KeyhanException(message: String) : Exception(message)

/** What a licence file holds, as [CredentialReader] understood it. */
class KeyhanCredential(val login: KeyhanLogin, /** Set when the file carries its own password. */ val password: String = "")

/** Reads a licence file. Throws [KeyhanException] when it isn't one. */
fun interface CredentialReader {
    fun read(name: String, bytes: ByteArray): KeyhanCredential
}

/**
 * Keyhan's libraries and the licence file reader belong to a separate bundle (app/keyhan, see the
 * README) that is not in the public repository. Builds without it work, minus Keyhan.
 */
object KeyhanSupport {
    private const val READER = "app.tunely.keyhan.UsfReader"

    /** Larger than any licence file. */
    const val MAX_FILE = 1 shl 20

    /** The bundle was there when this app was built. The phone's processor may still not be supported. */
    val built: Boolean get() = BuildConfig.KEYHAN

    /** Why Keyhan can't run here, or null if it can. */
    fun problem(): String? = when {
        !built -> "This build of Tunely does not include Keyhan"
        else -> loadError?.let { "Keyhan's library does not run on this phone (${it.message?.take(120) ?: it.javaClass.simpleName})" }
    }

    private val loadError: Throwable? by lazy {
        try {
            System.loadLibrary("core-api")
            Netstack.stats()
            null
        } catch (e: Throwable) {
            e
        }
    }

    fun read(name: String, bytes: ByteArray): KeyhanCredential {
        val reader = try {
            Class.forName(READER).getDeclaredConstructor().newInstance() as CredentialReader
        } catch (_: ReflectiveOperationException) {
            throw KeyhanException("This build of Tunely does not include Keyhan")
        }
        return reader.read(name, bytes)
    }

    /** Where Keyhan's library writes its own log: the app's private storage. */
    fun logFile(ctx: Context): String = ctx.cacheDir.resolve("keyhan.log").path
}
