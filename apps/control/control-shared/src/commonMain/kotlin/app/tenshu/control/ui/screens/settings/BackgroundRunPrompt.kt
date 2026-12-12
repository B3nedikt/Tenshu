package app.tenshu.control.ui.screens.settings

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import app.tenshu.control.shared.resources.Res
import app.tenshu.control.shared.resources.background_prompt_accept
import app.tenshu.control.shared.resources.background_prompt_body
import app.tenshu.control.shared.resources.background_prompt_decline
import app.tenshu.control.shared.resources.background_prompt_title
import org.jetbrains.compose.resources.stringResource

/**
 * Whether to ask, once, that Control be allowed to start on its own (Android, `UnreachableReason.Blocked`).
 *
 * ⚠⚠ Only on phones whose maker stops background apps. On those, another Tenshu app's bind to a
 * stopped Control is refused until Control is on the vendor's autostart list, and nothing in
 * Android can read or set that list, so asking is all there is. On stock Android the bind starts
 * Control by itself, and the question would be noise.
 *
 * ⚠ Asked from Home after set-up (the [PlatformFirstRunPrompt] seam), never during onboarding:
 * the user has to know what Control is for before being asked to keep it alive. Either answer is
 * recorded, so it never nags; Settings keeps the way back.
 */
internal fun shouldAskToRunInBackground(active: Boolean, restrictiveMaker: Boolean, answered: Boolean): Boolean =
    active && restrictiveMaker && !answered

/**
 * The one-time question. [onAccept] opens the vendor's settings; both answers call [onAnswered]
 * first, so a settings screen that cannot be opened still never asks again.
 */
@Composable
internal fun BackgroundRunPrompt(
    show: Boolean,
    onAnswered: () -> Unit,
    onAccept: () -> Unit,
) {
    var dismissed by remember { mutableStateOf(false) }
    if (!show || dismissed) return

    fun answer(accepted: Boolean) {
        dismissed = true
        onAnswered()
        if (accepted) onAccept()
    }

    AlertDialog(
        onDismissRequest = { answer(accepted = false) },
        title = { Text(stringResource(Res.string.background_prompt_title)) },
        text = { Text(stringResource(Res.string.background_prompt_body)) },
        confirmButton = {
            Button(onClick = { answer(accepted = true) }) {
                Text(stringResource(Res.string.background_prompt_accept))
            }
        },
        dismissButton = {
            TextButton(onClick = { answer(accepted = false) }) {
                Text(stringResource(Res.string.background_prompt_decline))
            }
        },
    )
}
