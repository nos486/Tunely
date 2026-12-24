package app.tunely.mac.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.data.Store
import app.tunely.mac.MacHost
import app.tunely.mac.Tunnels
import app.tunely.service.ConnectionTests
import app.tunely.service.IpChecks
import app.tunely.service.Phase
import app.tunely.service.TestResult
import app.tunely.service.TunnelHub
import app.tunely.ssh.KeyTools
import app.tunely.ssh.formatBytes
import app.tunely.ui.TnIcons

/** One connection: how it is doing, how to use it, and what is known about it. */
@Composable
fun DetailsPage(id: String, host: MacHost, actions: Actions) {
    val vault by Store.vault.collectAsState()
    val statuses by TunnelHub.status.collectAsState()
    val route by host.route.collectAsState()
    val tests by ConnectionTests.results.collectAsState()
    val checking by IpChecks.checking.collectAsState()
    val errors by IpChecks.errors.collectAsState()
    val now by rememberNow()
    val p = vault.profiles.firstOrNull { it.id == id }
    if (p == null) {
        LaunchedEffect(Unit) { actions.back() }
        return
    }
    val s = statuses[id]
    val runs = id in vault.running
    val hasMac = vault.vpnEntry?.id == id
    val state = stateOf(p, vault, statuses, route, now)
    val up = runs && s?.phase == Phase.CONNECTED

    PageFrame(p.displayName, "${kindName(p)}  ·  ${p.address.substringAfter(" · ")}", onBack = actions::back, actions = {
        when {
            !runnable(p, host) -> Tag(if (Tunnels.supported(p)) "Not in this build" else "Not on the Mac yet")
            runs -> {
                if (!hasMac) Action("Use for this Mac", strong = true) { actions.start(p, system = true) }
                Action("Stop", color = Status.Bad) { actions.tunnels.stop(id) }
            }
            else -> {
                Action("Proxy only") { actions.start(p, system = false) }
                Action("Connect", strong = true) { actions.start(p, system = true) }
            }
        }
        IconAction(TnIcons.Edit, "Edit") { actions.edit(p) }
        MenuOf({ choices(p, host, actions, runs, details = false) }) { open -> IconAction(TnIcons.More, "More", onClick = open) }
    }) {
        Panel(active = runs) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Badge(p, vault.exitIps[id], 40.dp)
                Column(Modifier.weight(1f)) {
                    Text(state.short, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = if (state.mood == Mood.OFF) MaterialTheme.colorScheme.onSurface else state.color)
                    if (state.text.isNotEmpty()) Note(state.text)
                }
                val waiting = runs && s?.phase == Phase.RECONNECTING
                if (waiting) Action("Try now") { actions.tunnels.kick(id) }
            }
            if (up) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Fact("Connected for", duration(now - s!!.since), Modifier.weight(1f))
                    Fact("Received", formatBytes(s.received), Modifier.weight(1f))
                    Fact("Sent", formatBytes(s.sent), Modifier.weight(1f))
                    if (s.latencyMs >= 0) Fact("Answers in", "${s.latencyMs} ms", Modifier.weight(1f))
                    if (s.reconnects > 0) Fact("Reconnected", "${s.reconnects} times", Modifier.weight(1f))
                }
                val speeds = Traffic.of(id)
                Column {
                    Note("${formatBytes(speeds.lastOrNull()?.down ?: 0)}/s down, ${formatBytes(speeds.lastOrNull()?.up ?: 0)}/s up")
                    Sparkline(speeds.map { it.down + it.up }, MaterialTheme.colorScheme.secondary, Modifier.fillMaxWidth().height(48.dp))
                }
            }
        }

        val port = s?.proxyPort ?: 0
        val path = vault.pathOf(id).dropLast(1).mapNotNull(Store::profile)
        val above = vault.above(id).filter { it != id }.mapNotNull(Store::profile)
        val hops = if (p.isSsh) Store.chainFor(p)?.dropLast(1)?.map { it.displayName } ?: listOf("a deleted connection") else emptyList()
        val rows = buildList<@Composable () -> Unit> {
            if (runs) add {
                Setting(
                    "Its way",
                    (listOf("This Mac") + path.map { it.displayName } + hops.map { "$it (jump host)" } + p.displayName + "Internet").joinToString("  →  ") +
                        if (above.isEmpty()) "" else "\n${above.joinToString(", ") { it.displayName }} ${if (above.size == 1) "goes" else "go"} through it, and ${if (above.size == 1) "stops" else "stop"} with it.",
                ) {}
            }
            if (runs && port > 0) add {
                Setting("SOCKS5 proxy", "127.0.0.1:$port, for programs that take one") {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Action("Copy") { actions.copy("127.0.0.1:$port") }
                        Action("For Terminal") { actions.copy("export ALL_PROXY=socks5h://127.0.0.1:$port", "Copied. Paste it in Terminal") }
                    }
                }
            }
            if (runnable(p, host) && (!p.isKeyhan || up)) add {
                val ip = vault.exitIps[id]
                val text = when {
                    id in checking -> "Checking…"
                    errors[id] != null -> errors.getValue(id)
                    ip != null -> listOf(ip.ip, ip.flag, ip.countryName).filter { it.isNotEmpty() }.joinToString("  ")
                    else -> "Not checked yet"
                }
                Setting("Exit address", text, if (errors[id] != null) Status.Bad else muted) { Action("Check", enabled = checking.isEmpty()) { IpChecks.runFor(listOf(p)) } }
            }
            if (runnable(p, host) && !p.isKeyhan) add {
                val t = tests[id]
                Setting(
                    "Test",
                    when (t) {
                        is TestResult.Ok -> "It answered in ${t.ms} ms"
                        is TestResult.Failed -> t.message
                        TestResult.Running -> "Testing…"
                        null -> "Connects once, directly, and says how long it took"
                    },
                    when (t) {
                        is TestResult.Ok -> Status.Good
                        is TestResult.Failed -> Status.Bad
                        else -> muted
                    },
                ) { Action("Test", enabled = t != TestResult.Running) { ConnectionTests.runFor(listOf(p)) } }
            }
            val last = s?.lastError.orEmpty()
            if (last.isNotBlank() && state.text.isNotEmpty() && last !in state.text) add { Setting("Last problem", last) {} }
        }
        if (rows.isNotEmpty()) Rows(*rows.toTypedArray())

        if (p.forwards.isNotEmpty()) {
            Caption("Port forwards")
            Rows(*p.forwards.map { f ->
                @Composable {
                    val fs = s?.forwards?.get(f.id)
                    val (color, note) = when {
                        !f.enabled -> Status.Off to "Off"
                        fs == null || !runs -> Status.Off to if (up) "Waiting" else "Not connected"
                        fs.ok -> Status.Good to fs.message
                        else -> Status.Bad to "${fs.message}, trying again"
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Dot(color)
                        Column {
                            Text(forwardTitle(f), fontWeight = FontWeight.Medium)
                            Note(note.ifBlank { "Ready" })
                        }
                    }
                }
            }.toTypedArray())
        }

        if (p.isSsh) {
            val alias = "${p.host}:${p.port}"
            val keys = Store.knownHostsFor(alias)
            Caption("Server identity")
            Panel {
                if (keys.isEmpty()) Note("Not seen yet. The key it shows on the first connection is trusted from then on.")
                else {
                    keys.forEach { (k, v) ->
                        SelectionContainer {
                            Column {
                                Note(k.substringAfter('|'))
                                Text(KeyTools.fingerprintOfBase64(v), fontFamily = Mono, fontSize = 11.5.sp)
                            }
                        }
                    }
                    Row { Action("Forget") { actions.save { Store.forgetHost(alias) } } }
                }
            }
        }
    }
}

@Composable
private fun Fact(label: String, value: String, modifier: Modifier) = Column(modifier) {
    Note(label)
    Text(value, fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium, maxLines = 1)
}
