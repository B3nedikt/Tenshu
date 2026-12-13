package app.tenshu.control.ui.screens.settings

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import app.tenshu.ui.background.VendorBackgroundSettings

private const val PREFS = "control_background_prompt"
private const val KEY_ANSWERED = "answered"

/**
 * Android asks, once, that Control be allowed to start on its own, on phones whose maker stops
 * background apps ([shouldAskToRunInBackground] has why).
 *
 * ⚠ No `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`: Play rejects it as a general reliability measure
 * (`play-store-declarations.md` §2), and Doze is not what blocks the bind. The vendor autostart list
 * is, and the user sets that themselves on the screen this opens.
 */
@Composable
actual fun PlatformFirstRunPrompt(active: Boolean) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    // Read once, not per recomposition of Control's root: the prompt's own `dismissed` covers the session.
    val answered = remember(prefs) { prefs.getBoolean(KEY_ANSWERED, false) }
    val restrictive = remember { VendorBackgroundSettings.skinStopsBackgroundApps() }
    BackgroundRunPrompt(
        show = shouldAskToRunInBackground(active, restrictive, answered),
        onAnswered = { prefs.edit().putBoolean(KEY_ANSWERED, true).apply() },
        onAccept = { VendorBackgroundSettings.open(context) },
    )
}
