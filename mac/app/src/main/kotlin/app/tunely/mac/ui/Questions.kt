package app.tunely.mac.ui

import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import app.tunely.data.Store
import app.tunely.mac.MacHost
import app.tunely.service.TunnelHub

/** What a server asks while signing in, and a server that is not the one it was. */
@Composable
fun Questions(host: MacHost, actions: Actions) {
    val questions by host.questions.collectAsState()
    val q = questions.firstOrNull()
    when {
        q == null -> {}
        q.told -> Sheet(q.title, {}, {
            if (q.copy.isNotEmpty()) Action("Copy") { actions.copy(q.copy) }
            Action("OK", strong = true) { q.answer(null) }
        }) {
            Text(q.hint)
            if (q.copy.isNotEmpty()) SelectionContainer { Text(q.copy, fontFamily = Mono) }
        }
        q.choices.isNotEmpty() -> Sheet(q.title, {}, { Action("Cancel") { q.answer(null) } }) {
            Note(q.profile.displayName)
            q.choices.forEach { c -> Option(c, "", false) { q.answer(c) } }
        }
        else -> {
            var text by remember(q) { mutableStateOf("") }
            Sheet(q.profile.displayName, {}, {
                Action("Cancel") { q.answer(null) }
                Action("OK", strong = true) { q.answer(text) }
            }) {
                if (q.hint.isNotBlank()) Note(q.hint)
                Field(q.title, text, { text = it })
            }
        }
    }
    val keys by TunnelHub.hostKeyAlerts.collectAsState()
    keys.firstOrNull()?.let { k ->
        Sheet("${k.profileName}: the server's identity changed", {}, {
            Action("Trust the new key", color = Status.Bad) {
                actions.save { Store.putKnownHost(k.keyId, k.newKeyBase64) }
                TunnelHub.dismissHostKey(k)
            }
            Action("Keep blocked", strong = true) { TunnelHub.dismissHostKey(k) }
        }) {
            Text("${k.alias} has another key than last time. If you did not set the server up again, someone may be in between.")
            SelectionContainer { Note("Before: ${k.oldFingerprint}\nNow: ${k.newFingerprint}") }
        }
    }
}
