package app.tunely.mac.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.data.Level
import app.tunely.data.LogBus
import app.tunely.ui.TnIcons
import java.text.SimpleDateFormat
import java.util.Date

@Composable
fun LogPage(actions: Actions) {
    val all by LogBus.lines.collectAsState()
    var problems by remember { mutableStateOf(false) }
    val lines = if (problems) all.filter { it.level == Level.WARN || it.level == Level.ERROR } else all
    val clock = remember { SimpleDateFormat("HH:mm:ss") }
    PageFrame("Logs", onBack = actions::back, actions = {
        Choice(listOf(false to "All", true to "Problems"), problems) { problems = it }
        Action("Copy", enabled = lines.isNotEmpty(), icon = TnIcons.Copy) {
            actions.copy(lines.joinToString("\n") { "${clock.format(Date(it.time))} ${it.profileName?.let { n -> "$n: " }.orEmpty()}${it.text}" })
        }
        Action("Clear", enabled = all.isNotEmpty()) { LogBus.clear() }
    }, scroll = false) {
        if (lines.isEmpty()) Note(if (problems) "No problems" else "Nothing has happened yet")
        else SelectionContainer {
            LazyColumn(Modifier.fillMaxSize().padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                items(lines.asReversed()) { l ->
                    val color = when (l.level) {
                        Level.OK -> Status.Good
                        Level.WARN -> Status.Warn
                        Level.ERROR -> Status.Bad
                        Level.INFO -> MaterialTheme.colorScheme.onSurface
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(clock.format(Date(l.time)), Modifier.width(62.dp), fontFamily = Mono, fontSize = 11.5.sp, color = muted)
                        Column {
                            l.profileName?.let { Note(it) }
                            Text(l.text, fontSize = 12.5.sp, lineHeight = 17.sp, color = color)
                        }
                    }
                }
            }
        }
    }
}
