package app.tenshu.control.ui.screens.sync

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.tenshu.control.shared.resources.Res
import app.tenshu.control.shared.resources.add_device_code_copied_notice
import app.tenshu.control.shared.resources.add_device_code_label
import app.tenshu.control.shared.resources.sync_dashboard_copy_clipboard
import app.tenshu.ui.input.AppTextField
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource

/** How long a copied pairing code may stay on the clipboard (threat model T-C-06, T-P-19). */
internal const val PAIRING_CODE_CLIPBOARD_SECONDS = 60

/**
 * Wipes [code] off the clipboard, but only while the clipboard still holds it: a code the user has
 * since replaced with something else is not ours to clear. A platform that will not let this app
 * read the clipboard (Android, from the background) reads `null` here and is left alone.
 */
@Suppress("DEPRECATION")
internal fun clearPairingCodeFromClipboard(clipboard: ClipboardManager, code: String) {
    if (clipboard.getText()?.text == code) clipboard.setText(AnnotatedString(""))
}

/**
 * The pairing code beside its QR, as read-only text with a Copy button: the path for a device that
 * cannot scan this screen, above all a browser on the same computer. The copy is the same secret as
 * the QR, so it is wiped after [PAIRING_CODE_CLIPBOARD_SECONDS], or at once when the screen goes
 * away first (paired, stopped, expired).
 */
@Composable
internal fun PairingCodeField(code: String, modifier: Modifier = Modifier) {
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    // Bumped per copy, so a second copy restarts the window rather than inheriting the first's.
    var copies by remember { mutableIntStateOf(0) }
    var pending by remember { mutableStateOf(false) }

    LaunchedEffect(copies) {
        if (copies == 0) return@LaunchedEffect
        delay(PAIRING_CODE_CLIPBOARD_SECONDS * 1_000L)
        clearPairingCodeFromClipboard(clipboard, code)
        pending = false
    }
    DisposableEffect(code) {
        onDispose { if (pending) clearPairingCodeFromClipboard(clipboard, code) }
    }

    Text(
        stringResource(Res.string.add_device_code_label),
        style = MaterialTheme.typography.labelLarge,
        modifier = modifier,
    )
    Spacer(modifier = Modifier.height(4.dp))
    AppTextField(
        value = code,
        onValueChange = {},
        readOnly = true,
        modifier = Modifier.fillMaxWidth(),
        trailingIcon = {
            IconButton(
                onClick = {
                    @Suppress("DEPRECATION")
                    clipboard.setText(AnnotatedString(code))
                    pending = true
                    copies++
                }
            ) {
                Icon(
                    Icons.Default.ContentCopy,
                    contentDescription = stringResource(Res.string.sync_dashboard_copy_clipboard),
                )
            }
        },
    )
    if (pending) {
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = stringResource(Res.string.add_device_code_copied_notice, PAIRING_CODE_CLIPBOARD_SECONDS),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
