package app.tunely.mac.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.data.DnsRoute
import app.tunely.data.DnsSettings
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.vpn.DnsResolver
import app.tunely.vpn.DnsUpstream
import app.tunely.vpn.DnsWire
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val ways = listOf(
    Triple(DnsRoute.REMOTE, "At the other end", "The last server on the way looks names up. The usual choice."),
    Triple(DnsRoute.TUNNEL, "Your DNS servers, through the connection", "Asked through all of its way, so nobody near you sees the names."),
    Triple(DnsRoute.FIRST_HOP, "Your DNS servers, through the first connection only", "For connections that go through others: DNS leaves them early."),
    Triple(DnsRoute.DIRECT, "Your DNS servers, directly", "Asked from this Mac's own network, outside the VPN."),
)

private val known = listOf(
    "Cloudflare" to "https://cloudflare-dns.com/dns-query",
    "Google" to "https://dns.google/dns-query",
    "Quad9" to "https://dns.quad9.net/dns-query",
    "Cloudflare (DoT)" to "tls://one.one.one.one",
    "Google (DoT)" to "tls://dns.google",
    "1.1.1.1" to "1.1.1.1",
    "8.8.8.8" to "8.8.8.8",
)

/** DNS settings while they are being changed. */
class DnsDraft(first: DnsSettings) {
    var route by mutableStateOf(first.route)
    var text by mutableStateOf(first.servers.joinToString("\n"))
    var cache by mutableStateOf(first.cache)
    var alone by mutableStateOf(first.alone)

    val servers: List<String> get() = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
    val value: DnsSettings get() = DnsSettings(route, servers, cache, alone)

    /** Why these can't be used, or null. */
    val problem: String?
        get() {
            val bad = servers.filter { DnsUpstream.parse(it) == null }
            return when {
                bad.isNotEmpty() -> "Not a DNS server: ${bad.joinToString(", ")}"
                (route != DnsRoute.REMOTE || alone) && servers.isEmpty() -> "Enter at least one DNS server"
                else -> null
            }
        }
}

@Composable
fun DnsPage(actions: Actions) {
    var saved by remember { mutableStateOf(Store.vault.value.dns) }
    val draft = remember { DnsDraft(saved) }
    val changed = draft.value != saved
    PageFrame("DNS", "Who looks up the names of sites", onBack = actions::back, actions = {
        if (changed) {
            Action("Undo") {
                draft.route = saved.route
                draft.text = saved.servers.joinToString("\n")
                draft.cache = saved.cache
                draft.alone = saved.alone
            }
            Action("Save", strong = true, enabled = draft.problem == null) {
                actions.save {
                    Store.setDns(draft.value)
                    saved = draft.value
                    actions.say("Saved")
                }
            }
        }
    }) {
        Caption("While the VPN is on")
        DnsForm(draft)
        Caption("Without the VPN")
        Panel {
            Toggle("Use my DNS servers too", "They are asked directly while the firewall is on. Otherwise this Mac's network looks names up, as if Tunely weren't there.", draft.alone) { draft.alone = it }
        }
        Note("A connection can have DNS settings of its own, in Edit. Programs that use a connection's proxy look names up their own way.")
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DnsForm(draft: DnsDraft) {
    Panel { ways.forEach { (route, title, text) -> Option(title, text, draft.route == route) { draft.route = route } } }
    if (draft.route == DnsRoute.REMOTE && !draft.alone) return
    Panel {
        Field("DNS servers, one on each line, tried in order", draft.text, { draft.text = it }, Modifier.fillMaxWidth(), hint = "https://cloudflare-dns.com/dns-query", lines = 3)
        draft.problem?.let { Note(it, Status.Bad) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            known.forEach { (name, server) ->
                val on = server in draft.servers
                Action(name, color = if (on) accent else muted) { draft.text = (if (on) draft.servers - server else draft.servers + server).joinToString("\n") }
            }
        }
        Note("1.1.1.1 is plain DNS, tcp://1.1.1.1 plain over TCP, https:// is DoH and tls:// is DoT.")
    }
    Panel { Toggle("Keep answers", "A name is asked once, until its answer expires", draft.cache) { draft.cache = it } }
    DnsTest(draft)
}

@Composable
private fun DnsTest(draft: DnsDraft) {
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("google.com") }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    Panel {
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Field("Try it", name, { name = it }, Modifier.weight(1f))
            Action(if (busy) "Looking it up…" else "Look up", enabled = !busy && name.isNotBlank() && draft.problem == null) {
                busy = true
                scope.launch {
                    result = withContext(Dispatchers.IO) { lookUp(name.trim(), draft.value) }
                    busy = false
                }
            }
        }
        result?.let { (ok, text) -> SelectionContainer { Text(text, fontFamily = Mono, fontSize = 12.sp, color = if (ok) Status.Good else Status.Bad) } }
    }
}

private fun lookUp(name: String, settings: DnsSettings): Pair<Boolean, String> = try {
    val start = System.currentTimeMillis()
    val (answer, server) = DnsResolver.resolve(DnsWire.query(name, DnsWire.TYPE_A, 0x5456), settings, useCache = false)
    val took = "${System.currentTimeMillis() - start} ms, $server"
    when (DnsWire.rcode(answer)) {
        DnsWire.RCODE_OK -> true to DnsWire.addresses(answer).joinToString(", ").ifEmpty { "No address for $name" } + "\n$took"
        DnsWire.RCODE_NXDOMAIN -> true to "$name does not exist\n$took"
        else -> false to "The server answered with error ${DnsWire.rcode(answer)}\n$took"
    }
} catch (e: Exception) {
    false to (e.message ?: e.javaClass.simpleName)
}

/** The DNS settings of one connection, in its form. */
class OwnDns(p: Profile) {
    var on by mutableStateOf(p.dns != null)
    val draft = DnsDraft(p.dns ?: Store.vault.value.dns)

    /** Null for the ones that hold for all. */
    fun checked(onProblem: (String) -> Unit): DnsSettings? {
        if (!on) return null
        draft.problem?.let(onProblem)
        return draft.value
    }
}

@Composable
fun OwnDnsPanel(own: OwnDns) {
    Panel { Toggle("DNS settings of its own", "While it has this Mac's traffic, instead of those of the firewall's page", own.on) { own.on = it } }
    if (own.on) Column(verticalArrangement = Arrangement.spacedBy(12.dp)) { DnsForm(own.draft) }
}

/** For the line that leads to the page. */
internal fun dnsSummary(d: DnsSettings): String {
    if (d.route == DnsRoute.REMOTE && d.alone) return d.servers.firstOrNull().orEmpty() + " without the VPN, and with it at the far end"
    val way = when (d.route) {
        DnsRoute.REMOTE -> return "Names are looked up at the far end"
        DnsRoute.TUNNEL -> "through the connection"
        DnsRoute.FIRST_HOP -> "through the first connection"
        DnsRoute.DIRECT -> "direct, outside the VPN"
    }
    return d.servers.firstOrNull().orEmpty() + (if (d.servers.size > 1) " +${d.servers.size - 1}" else "") + ", $way"
}
