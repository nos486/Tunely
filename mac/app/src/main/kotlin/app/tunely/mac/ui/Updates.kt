package app.tunely.mac.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.tunely.mac.UpdateState
import app.tunely.mac.Updates

/** Settings > Updates. */
@Composable
fun UpdatePanel(updates: Updates) {
    val state by updates.state.collectAsState()
    LaunchedEffect(Unit) { if (updates.supported && updates.state.value == UpdateState.Idle) updates.check() }
    Panel { State(updates, state, "Tunely for the Mac") }
}

/** On the other pages: only when there is something to do, or being done. */
@Composable
fun UpdateNote(updates: Updates) {
    val state by updates.state.collectAsState()
    val s = state
    val show = when (s) {
        is UpdateState.Available -> updates.isRelease
        is UpdateState.Downloading, is UpdateState.Installing -> true
        is UpdateState.Failed -> s.release != null
        else -> false
    }
    if (show) Box(Modifier.padding(start = 28.dp, end = 28.dp, top = 30.dp)) { Panel(active = true) { State(updates, s, "Update") } }
}

@Composable
private fun State(updates: Updates, s: UpdateState, title: String) {
    val mine = "You have ${updates.version.ifEmpty { "a build by hand" }}."
    when (s) {
        UpdateState.Idle -> Line(title, if (updates.supported) mine else "Only the installed Tunely.app can update itself.") {
            if (updates.supported) Action("Check") { updates.check() }
        }
        UpdateState.Checking -> Line(title, "Asking GitHub…") {}
        is UpdateState.UpToDate -> Line("Tunely is up to date", "$mine The newest on GitHub is ${s.release.version}.") { Action("Check again") { updates.check() } }
        is UpdateState.Available -> Line("Tunely ${s.release.version} is out", "$mine Tunely closes its connections, opens again as the new version, and connects again.") {
            Action("Update", strong = true) { updates.install(s.release) }
        }
        is UpdateState.Downloading -> {
            Line("Downloading Tunely ${s.release.version}", "${(s.part * 100).toInt()}%${if (s.release.size > 0) " of ${s.release.size / 1_000_000} MB" else ""}. Your connections stay up until it is done.") {}
            LinearProgressIndicator(progress = { s.part }, modifier = Modifier.fillMaxWidth())
        }
        is UpdateState.Installing -> Line("Installing Tunely ${s.release.version}", "It opens by itself in a moment.") {}
        is UpdateState.Failed -> Line("Not updated", s.message) {
            Action("Try again") { if (s.release != null) updates.install(s.release) else updates.check() }
        }
    }
}

@Composable
private fun Line(title: String, text: String, action: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium)
            Note(text)
        }
        action()
    }
}
