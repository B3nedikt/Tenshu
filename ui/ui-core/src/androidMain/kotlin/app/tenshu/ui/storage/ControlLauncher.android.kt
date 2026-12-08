package app.tenshu.ui.storage

import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext

/**
 * Open Control through its launcher intent, with no destination: Control lands where it would on a
 * tap of its icon.
 *
 * ⚠ Requires a `<queries>` entry for `app.tenshu.control.android` in the calling app's manifest.
 * Without it `getLaunchIntentForPackage` returns `null` under Android 11+ package visibility even
 * when Control is installed, and this returns `null`.
 *
 * ⚠ It carries no extra. A page inside Control is a settings topic (`control-settings-topics.md`
 * ST-6); Control no longer reads a destination from another app's intent.
 */
@Composable
actual fun rememberControlLauncher(): (() -> Unit)? {
    val context = LocalContext.current
    val intent = remember(context) {
        context.packageManager
            .getLaunchIntentForPackage(CONTROL_ANDROID_PACKAGE)
            ?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
    } ?: return null
    return remember(intent, context) { { context.startActivity(intent) } }
}

