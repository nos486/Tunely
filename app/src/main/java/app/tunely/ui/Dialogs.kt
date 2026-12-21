@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)

package app.tunely.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/** Dialogs never close from a stray tap outside them; only their buttons (or Back) close them. */
val SafeDialog = DialogProperties(dismissOnClickOutside = false)

/** Same, and Back does not close it either: the user has to choose. */
val BlockingDialog = DialogProperties(dismissOnClickOutside = false, dismissOnBackPress = false)

/**
 * A full-screen editor for anything with text fields. The confirm button sits in the top bar,
 * so the keyboard can never hide it, and the content scrolls above the keyboard.
 */
@Composable
fun FullScreenEditor(
    title: String,
    confirmText: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    confirmEnabled: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnClickOutside = false,
            dismissOnBackPress = true,
            decorFitsSystemWindows = false,
        ),
    ) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                DsTopBar(title = title, onClose = onDismiss) {
                    PrimaryButton(onClick = onConfirm, enabled = confirmEnabled) { Text(confirmText) }
                }
            },
        ) { pad ->
            Column(
                Modifier
                    .padding(pad)
                    .consumeWindowInsets(pad)
                    .imePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = Ds.screen, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                content()
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}
