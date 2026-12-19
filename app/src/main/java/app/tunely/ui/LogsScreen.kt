@file:OptIn(ExperimentalMaterial3Api::class)

package app.tunely.ui

import android.content.Intent
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.data.Level
import app.tunely.data.LogBus
import app.tunely.data.LogLine
import app.tunely.data.Store
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

private fun LogLine.asText(): String =
    "${timeFormat.format(Date(time))} ${level.name.padEnd(5)} " + (profileName?.let { "$it · " } ?: "") + text

@Composable
fun LogsScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val lines by LogBus.lines.collectAsState()
    val vault by Store.vault.collectAsState()
    var filter by remember { mutableStateOf("all") }

    val shown = lines.filter {
        when (filter) {
            "all" -> true
            "errors" -> it.level == Level.ERROR || it.level == Level.WARN
            else -> it.profileId == filter
        }
    }.asReversed()

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { BackTopBar("Logs", onBack) },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(selected = filter == "all", onClick = { filter = "all" }, label = { Text("All") })
                vault.profiles.forEach { p ->
                    FilterChip(selected = filter == p.id, onClick = { filter = p.id }, label = { Text(p.displayName) })
                }
                FilterChip(selected = filter == "errors", onClick = { filter = "errors" }, label = { Text("Problems") })
            }
            Surface(
                color = Color(0xFF111827),
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.weight(1f).fillMaxWidth().padding(16.dp),
            ) {
                if (shown.isEmpty()) {
                    Text("Nothing logged yet.", color = Color(0xFF9CA3AF), modifier = Modifier.padding(16.dp))
                }
                LazyColumn(contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    items(shown) { l -> LogRow(l) }
                }
            }
            Row(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    onClick = { clipboard.setText(AnnotatedString(shown.asReversed().joinToString("\n") { it.asText() })) },
                    modifier = Modifier.weight(1f).height(48.dp),
                ) { Text("Copy") }
                OutlinedButton(
                    onClick = {
                        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(Intent.EXTRA_TEXT, shown.asReversed().joinToString("\n") { it.asText() })
                        SystemChecks.tryStart(ctx, Intent.createChooser(send, "Share logs"))
                    },
                    modifier = Modifier.weight(1f).height(48.dp),
                ) { Text("Share") }
                OutlinedButton(onClick = { LogBus.clear() }, modifier = Modifier.weight(1f).height(48.dp)) {
                    Text("Clear", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
private fun LogRow(l: LogLine) {
    val levelColor = when (l.level) {
        Level.OK -> Color(0xFF4ADE80)
        Level.WARN -> Color(0xFFFBBF24)
        Level.ERROR -> Color(0xFFF87171)
        Level.INFO -> Color(0xFF7DD3FC)
    }
    Row {
        Text(timeFormat.format(Date(l.time)), color = Color(0xFF9CA3AF), fontFamily = Mono, fontSize = 11.5.sp, modifier = Modifier.width(66.dp))
        Text(
            when (l.level) { Level.ERROR -> "ERR"; else -> l.level.name },
            color = levelColor, fontFamily = Mono, fontSize = 11.5.sp, modifier = Modifier.width(44.dp),
        )
        Text(
            (l.profileName?.let { "$it · " } ?: "") + l.text,
            color = Color(0xFFE5E7EB), fontFamily = Mono, fontSize = 11.5.sp, lineHeight = 17.sp,
        )
    }
}
