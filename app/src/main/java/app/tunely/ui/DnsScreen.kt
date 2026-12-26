@file:OptIn(ExperimentalLayoutApi::class)

package app.tunely.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.data.DnsRoute
import app.tunely.data.DnsSettings
import app.tunely.data.Store
import app.tunely.vpn.AppRouter
import app.tunely.vpn.DnsResolver
import app.tunely.vpn.DnsUpstream
import app.tunely.vpn.DnsWire
import app.tunely.vpn.VpnBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private class RouteOption(val route: DnsRoute, val title: String, val subtitle: String)

private val routeOptions = listOf(
    RouteOption(
        DnsRoute.REMOTE, "Far end of the chain (default)",
        "The last server resolves names, and not your own DNS servers.",
    ),
    RouteOption(
        DnsRoute.TUNNEL, "Through the whole chain",
        "Your DNS servers, asked through the VPN connection and every connection under it.",
    ),
    RouteOption(
        DnsRoute.FIRST_HOP, "Through the first connection only",
        "Your DNS servers, asked through the first connection of the chain. DNS doesn't travel the rest of it.",
    ),
    RouteOption(
        DnsRoute.DIRECT, "Direct, outside the VPN",
        "Your DNS servers, asked from the phone's own network. Nothing of DNS goes through a tunnel.",
    ),
)

private val presets = listOf(
    "Cloudflare DoH" to "https://cloudflare-dns.com/dns-query",
    "Cloudflare DoT" to "tls://one.one.one.one",
    "Google DoH" to "https://dns.google/dns-query",
    "Google DoT" to "tls://dns.google",
    "Quad9 DoH" to "https://dns.quad9.net/dns-query",
    "1.1.1.1" to "1.1.1.1",
    "8.8.8.8" to "8.8.8.8",
)

/** The DNS settings being edited, on the global screen or in a connection's settings. */
class DnsDraft(initial: DnsSettings) {
    var route by mutableStateOf(initial.route)
    var serversText by mutableStateOf(initial.servers.joinToString("\n"))
    var cache by mutableStateOf(initial.cache)
    var alone by mutableStateOf(initial.alone)

    /** The servers are asked in some case. */
    val usesServers: Boolean get() = route != DnsRoute.REMOTE || alone

    val lines: List<String> get() = serversText.lines().map { it.trim() }.filter { it.isNotEmpty() }
    val bad: List<String> get() = lines.filter { DnsUpstream.parse(it) == null }

    fun value() = DnsSettings(route = route, servers = lines, cache = cache, alone = alone)

    /** Why these settings can't be saved, or null. */
    fun problem(): String? = when {
        bad.isNotEmpty() -> "Can't read: ${bad.joinToString(", ")}"
        usesServers && lines.isEmpty() -> "Add at least one DNS server, or don't use your own"
        else -> null
    }
}

/**
 * Saves DNS settings and makes a running VPN use them: the cache is cleared, and the VPN is
 * rebuilt when hev's mapped DNS has to be switched on or off.
 */
fun applyDns(old: DnsSettings, save: () -> Unit) {
    save()
    DnsResolver.clearCache()
    val next = Store.effectiveDns()
    if ((old.route == DnsRoute.REMOTE) != (next.route == DnsRoute.REMOTE)) VpnBridge.reloadDns()
}

/** The global DNS server: which way DNS goes while a connection runs as VPN, and which servers answer it. */
@Composable
fun DnsScreen(onBack: () -> Unit) {
    val draft = remember { DnsDraft(Store.vault.value.dns) }
    var error by remember { mutableStateOf<String?>(null) }

    fun save() {
        error = draft.problem()
        if (error != null) return
        applyDns(Store.effectiveDns()) { Store.setDns(draft.value()) }
        onBack()
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            BackTopBar("DNS server", onBack) {
                PrimaryButton(onClick = { save() }) { Text("Save") }
            }
        },
    ) { pad ->
        Column(
            Modifier
                .padding(pad)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Ds.screen, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(Ds.gapL),
        ) {
            error?.let { Note(it, Tone.Bad) }
            Text(
                "Used for every app while a connection runs as VPN, unless that connection has DNS settings of its own. " +
                    "Apps that use a connection's SOCKS proxy resolve names their own way.",
                fontSize = Ds.textMeta,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            DnsEditor(draft, global = true)
            Spacer(Modifier.height(24.dp))
        }
    }
}

/** Route, servers, cache and a lookup test for [draft]. [global]: also what holds without a connection. */
@Composable
fun DnsEditor(draft: DnsDraft, global: Boolean = false) {
    val scope = rememberCoroutineScope()
    var testName by remember { mutableStateOf("google.com") }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var cacheCount by remember { mutableStateOf(DnsResolver.cacheSize) }
    val lines = draft.lines
    val bad = draft.bad

    SectionCard(if (global) "With a VPN connection" else "Which way DNS goes") {
        routeOptions.forEach { o ->
            val on = o.route == draft.route
            Panel(
                onClick = { draft.route = o.route },
                color = if (on) Fill.active else Fill.inset,
                spacing = 1.dp,
                padding = PaddingValues(horizontal = 12.dp, vertical = 9.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatusDot(if (on) MaterialTheme.colorScheme.primary else StatusColors.Off)
                    Text(
                        o.title,
                        fontSize = Ds.textBody,
                        fontWeight = FontWeight.Medium,
                        color = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    )
                }
                Text(o.subtitle, fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.onSurfaceVariant, lineHeight = 15.sp)
            }
        }
    }

    if (global && AppRouter.supported) SectionCard("Without a VPN connection") {
        ListRow(
            "Use my DNS servers too",
            if (draft.alone) "Your DNS servers below are asked directly for as long as Tunely is on. If none of them can be reached, sites don't open."
            else "Off: names are looked up by the DNS server of the Wi-Fi or mobile network, as if Tunely weren't there.",
            trailing = { Toggle(draft.alone, { draft.alone = it }, Modifier.semantics { contentDescription = "Use my DNS servers too" }) },
        )
        if (draft.alone) PrivateDnsNote()
        val vault by Store.vault.collectAsState()
        if (draft.alone && vault.appRoutes.vpnOnly.isNotEmpty())
            Note("Not used while some apps may only use the VPN: their names have to go through it, and Android doesn't always say whose a name is. The others' names are then looked up by the network's DNS server.")
    }

    if (!draft.usesServers) return

    SectionCard("DNS servers") {
        Field(
            value = draft.serversText,
            onValueChange = { draft.serversText = it },
            label = { Text("One per line, tried in order") },
            textStyle = TextStyle(fontFamily = Mono, fontSize = 12.5.sp),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth(),
            supportingText = {
                Text(
                    if (bad.isNotEmpty()) "Can't read: ${bad.joinToString(", ")}"
                    else "1.1.1.1 · tcp://1.1.1.1 · https://host/dns-query (DoH) · tls://host (DoT)",
                    color = if (bad.isNotEmpty()) StatusColors.Bad else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
        )
        Caption("Add a known one")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            presets.forEach { (name, spec) ->
                Pill(name, selected = spec in lines) {
                    draft.serversText = if (spec in lines) lines.filter { it != spec }.joinToString("\n")
                    else (lines + spec).joinToString("\n")
                }
            }
        }
    }

    SectionCard("Cache") {
        SwitchRow(
            "Keep answers",
            "A name is asked once and the answer is reused until it expires (its TTL, at most an hour).",
            draft.cache,
        ) { draft.cache = it }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("$cacheCount names cached", fontSize = Ds.textMeta, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
            GhostButton(onClick = {
                DnsResolver.clearCache()
                cacheCount = 0
            }) { Text("Clear") }
        }
    }

    SectionCard("Test") {
        Field(
            value = testName,
            onValueChange = { testName = it },
            label = { Text("Name to look up") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth(),
        )
        TonalButton(
            onClick = {
                val name = testName.trim()
                if (name.isEmpty() || bad.isNotEmpty() || lines.isEmpty()) return@TonalButton
                testing = true
                testResult = null
                val settings = draft.value()
                scope.launch {
                    testResult = withContext(Dispatchers.IO) { runDnsTest(name, settings) }
                    testing = false
                }
            },
            enabled = !testing && lines.isNotEmpty() && bad.isEmpty(),
            modifier = Modifier.fillMaxWidth(),
        ) { Text(if (testing) "Looking up…" else "Look it up") }
        testResult?.let { (ok, text) ->
            SelectionContainer {
                Text(text, fontFamily = Mono, fontSize = Ds.textMono, color = if (ok) StatusColors.Good else StatusColors.Bad)
            }
        }
    }
}

/**
 * A connection's own DNS settings: off uses the global DNS server. Shown in the connection's
 * settings; [draft] is null while it uses the global ones.
 */
@Composable
fun ConnectionDnsSection(own: Boolean, onOwnChange: (Boolean) -> Unit, draft: DnsDraft, onOpenGlobal: () -> Unit) {
    SectionCard("DNS") {
        SwitchRow(
            "Own DNS settings",
            if (own) "Used while this connection holds the VPN, instead of the global DNS server."
            else "Off: uses the global DNS server (${globalSummary()}).",
            own,
            onOwnChange,
        )
        if (!own) GhostButton(onClick = onOpenGlobal) { Text("Open global DNS settings") }
    }
    if (own) DnsEditor(draft)
}

private fun globalSummary(): String = when (Store.vault.value.dns.route) {
    DnsRoute.REMOTE -> "far end of the chain"
    DnsRoute.TUNNEL -> "through the whole chain"
    DnsRoute.FIRST_HOP -> "through the first connection"
    DnsRoute.DIRECT -> "direct"
}

/** Asks [name] (A record) with [settings], bypassing the cache. Returns success and a line to show. */
private fun runDnsTest(name: String, settings: DnsSettings): Pair<Boolean, String> = try {
    val query = DnsWire.query(name, DnsWire.TYPE_A, (Math.random() * 65535).toInt())
    val start = System.currentTimeMillis()
    // Without a connection there is no other way than directly.
    val way = if (Store.chain.isEmpty()) settings.copy(route = DnsRoute.DIRECT) else settings
    val (answer, server) = DnsResolver.resolve(query, way, useCache = false)
    val ms = System.currentTimeMillis() - start
    val ips = DnsWire.addresses(answer)
    when (DnsWire.rcode(answer)) {
        DnsWire.RCODE_OK -> true to (if (ips.isEmpty()) "No address for $name" else ips.joinToString(", ")) + "\n$ms ms · $server"
        DnsWire.RCODE_NXDOMAIN -> true to "$name doesn't exist (NXDOMAIN)\n$ms ms · $server"
        else -> false to "The server answered with error ${DnsWire.rcode(answer)}\n$server"
    }
} catch (e: Exception) {
    false to (e.message ?: e.javaClass.simpleName)
}
