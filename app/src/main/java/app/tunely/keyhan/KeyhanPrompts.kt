package app.tunely.keyhan

import android.content.Context
import app.tunely.data.Profile
import app.tunely.service.Notifier
import com.ppnetsec.corejni.CoreJniWrapper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** Something the Keyhan server wants from the user while signing in. */
sealed interface KeyhanPrompt {
    val profileId: String

    /** A one-time code, or another text. [answer] gets null when the user cancels. */
    class Text(
        override val profileId: String,
        val title: String,
        val hint: String,
        val isCode: Boolean = false,
        val answer: (String?) -> Unit,
    ) : KeyhanPrompt

    /** Which way to confirm the sign-in. [methods] is a set of bits; [answer] gets one of them. */
    class Method(override val profileId: String, val methods: Int, val answer: (Int?) -> Unit) : KeyhanPrompt {
        /** The methods offered, with their names. */
        val choices: List<Pair<Int, String>>
            get() = NAMES.filter { (bit, _) -> methods and bit != 0 }

        private companion object {
            val NAMES = listOf(
                CoreJniWrapper.AUTH_CODE to "One-time code",
                CoreJniWrapper.AUTH_PUSH to "Approve in the authenticator app",
                CoreJniWrapper.AUTH_PASSWORD to "Password",
            )
        }
    }

    /** Nothing to answer here; the user does something elsewhere. */
    class Info(override val profileId: String, val title: String, val text: String, val copy: String? = null) : KeyhanPrompt
}

/** The questions waiting for the user, shown over whatever screen is open. */
object KeyhanPrompts {
    private val _open = MutableStateFlow<List<KeyhanPrompt>>(emptyList())
    val open: StateFlow<List<KeyhanPrompt>> = _open

    /** Signing in waits for the user until this is false. */
    @Volatile private var asked: Set<String> = emptySet()

    fun waiting(profileId: String): Boolean = profileId in asked

    fun show(ctx: Context, profile: Profile, prompt: KeyhanPrompt) {
        asked = asked + prompt.profileId
        _open.update { it + prompt }
        val text = when (prompt) {
            is KeyhanPrompt.Text -> prompt.hint.ifBlank { prompt.title }
            is KeyhanPrompt.Method -> "Choose how to confirm the sign-in"
            is KeyhanPrompt.Info -> prompt.text
        }
        // On one of the library's own threads, where an exception would take the app down.
        runCatching { Notifier.alert(ctx, ("keyhan" + profile.id).hashCode(), profile.displayName, text) }
    }

    /** The user answered or closed [prompt]. */
    fun done(prompt: KeyhanPrompt) = _open.update { list -> list.filterNot { it === prompt } }

    /** Signed in, or gave up: nothing more to ask. */
    fun clear(profileId: String) {
        asked = asked - profileId
        _open.update { list -> list.filterNot { it.profileId == profileId } }
    }
}
