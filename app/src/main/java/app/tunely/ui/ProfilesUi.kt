@file:OptIn(ExperimentalMaterial3Api::class)

package app.tunely.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tunely.data.AppRoutes
import app.tunely.data.RouteProfile
import app.tunely.data.Store
import app.tunely.geo.GeoRules
import app.tunely.vpn.AppRouter

/** Does [change], which puts another routing profile to use, and gets the lists that its rules need. */
fun switchProfile(change: () -> Unit) {
    change()
    GeoRules.sync(onlyMissing = true)
}

/** The routing profile in use, at the top of the pages that show or change what is in it. A tap leads to the others.
 *  [onOpen] opens the page of one, or of a new one for null. */
@Composable
fun ProfileButton(onOpen: (String?) -> Unit) {
    val vault by Store.vault.collectAsState()
    var open by rememberSaveable { mutableStateOf(false) }
    val cs = MaterialTheme.colorScheme
    Row(
        Modifier.height(34.dp).clip(CircleShape).background(Fill.active)
            .clickable(role = Role.Button, onClickLabel = "Switch profile") { open = true }.padding(start = 11.dp, end = 9.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(TnIcons.Route, "Profile", Modifier.size(15.dp), tint = cs.primary)
        Text(vault.currentRoutes.name, Modifier.widthIn(max = 120.dp), fontSize = 13.sp, fontWeight = FontWeight.Medium, color = cs.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Icon(TnIcons.ChevronDown, null, Modifier.size(14.dp), tint = cs.primary)
    }
    if (open) ProfileSheet({ open = false }) {
        open = false
        onOpen(it)
    }
}

/** Every routing profile. A tap uses it at once, also while connected. */
@Composable
private fun ProfileSheet(onDismiss: () -> Unit, onOpen: (String?) -> Unit) {
    val vault by Store.vault.collectAsState()
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surface) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = Ds.screen, end = Ds.screen, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(Ds.gapM),
        ) {
            Column(Modifier.padding(start = 2.dp, bottom = 4.dp)) {
                Text("Profiles", fontWeight = FontWeight.SemiBold, fontSize = Ds.textTitle)
                Muted("Each has its own choices for apps, sites and IP addresses. What you change is saved in the one in use.")
            }
            vault.routeProfiles.forEach { p ->
                Option(
                    p.name, p.summary, p.id == vault.routeProfile,
                    trailing = { IconAction(TnIcons.Edit, "Edit ${p.name}", { onOpen(p.id) }, size = Ds.controlSmall) },
                ) {
                    switchProfile { Store.useRoutes(p.id) }
                    onDismiss()
                }
            }
            TonalButton(onClick = { onOpen(null) }, modifier = Modifier.padding(top = 4.dp).fillMaxWidth()) {
                Icon(TnIcons.Plus, null, Modifier.padding(end = 6.dp).size(16.dp))
                Text("New profile")
            }
        }
    }
}

/** Another name for the profile [id], or its end. */
@Composable
fun EditProfileScreen(id: String, onBack: () -> Unit) {
    val vault by Store.vault.collectAsState()
    // Kept, so the page stays as it is while it closes after a delete.
    val p = remember { vault.routeProfiles.find { it.id == id } } ?: return
    var name by rememberSaveable { mutableStateOf(p.name) }
    var deleting by rememberSaveable { mutableStateOf(false) }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            BackTopBar("Edit profile", onBack) {
                PrimaryButton(enabled = name.isNotBlank(), onClick = {
                    Store.renameRoutes(p.id, name)
                    onBack()
                }) { Text("Save") }
            }
        },
    ) { pad ->
        Column(
            Modifier.padding(pad).imePadding().verticalScroll(rememberScrollState()).padding(start = Ds.screen, end = Ds.screen, top = 4.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(Ds.gapM),
        ) {
            Field(name, { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Muted(p.summary, Modifier.padding(horizontal = 4.dp))
            if (vault.routeProfiles.size > 1) DangerButton(onClick = { deleting = true }, modifier = Modifier.fillMaxWidth()) { Text("Delete this profile") }
        }
    }
    if (deleting) AlertDialog(
        onDismissRequest = { deleting = false },
        properties = SafeDialog,
        title = { Text("Delete ${p.name}?") },
        text = { Text("Its choices for apps, sites and addresses are deleted. Your connections stay.") },
        confirmButton = {
            GhostButton(onClick = {
                deleting = false
                switchProfile { Store.deleteRoutes(p.id) }
                onBack()
            }) { Text("Delete", color = StatusColors.Bad) }
        },
        dismissButton = { GhostButton(onClick = { deleting = false }) { Text("Cancel") } },
    )
}

/** What a new profile starts with. */
private enum class Start { EMPTY, ONLINE, VPN, COPY }

/** [onPick] goes on to choose the apps of a profile that is about a few. It is made after that, so nothing is cut off before. */
@Composable
fun NewProfileScreen(onBack: () -> Unit, onPick: (RouteProfile) -> Unit) {
    val vault by Store.vault.collectAsState()
    val current = vault.currentRoutes
    var name by rememberSaveable { mutableStateOf("") }
    var start by rememberSaveable { mutableStateOf(Start.EMPTY) }
    val usual = "Profile ${vault.routeProfiles.size + 1}"

    fun next() {
        val made = RouteProfile(name = name.trim().ifEmpty { usual })
        when (start) {
            Start.ONLINE -> onPick(made.copy(appRoutes = AppRoutes().withOthers(AppRoutes.BLOCK)))
            Start.VPN -> onPick(made.copy(appRoutes = AppRoutes().withOthers(AppRoutes.DIRECT)))
            Start.EMPTY, Start.COPY -> {
                switchProfile { Store.addRoutes(if (start == Start.COPY) current.copy(id = made.id, name = made.name) else made) }
                onBack()
            }
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            BackTopBar("New profile", onBack) {
                PrimaryButton(onClick = { next() }) { Text(if (start == Start.ONLINE || start == Start.VPN) "Choose apps" else "Create") }
            }
        },
    ) { pad ->
        LazyColumn(
            modifier = Modifier.imePadding(),
            contentPadding = PaddingValues(start = Ds.screen, end = Ds.screen, top = pad.calculateTopPadding() + 4.dp, bottom = pad.calculateBottomPadding() + 24.dp),
            verticalArrangement = Arrangement.spacedBy(Ds.gapM),
        ) {
            item { Field(name, { name = it }, label = { Text("Name") }, placeholder = { Text(usual) }, singleLine = true, modifier = Modifier.fillMaxWidth()) }
            item { Caption("Start with", Modifier.padding(start = 4.dp, top = 6.dp)) }
            item { Option("Empty", "All apps use the VPN, and there are no rules", start == Start.EMPTY) { start = Start.EMPTY } }
            if (AppRouter.supported) {
                item { Option("Only some apps have internet", "They use the VPN, and all others are blocked", start == Start.ONLINE) { start = Start.ONLINE } }
                item { Option("Only some apps use the VPN", "All others go direct", start == Start.VPN) { start = Start.VPN } }
            }
            item { Option("Copy of ${current.name}", current.summary, start == Start.COPY) { start = Start.COPY } }
            item { Muted("It is used at once. Then choose more for it in the Firewall tab, under Apps and Rules.", Modifier.padding(horizontal = 4.dp)) }
        }
    }
}
