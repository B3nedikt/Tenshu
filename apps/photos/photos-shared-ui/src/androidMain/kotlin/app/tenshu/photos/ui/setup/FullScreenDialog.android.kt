package app.tenshu.photos.ui.setup

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat

/** ⚠ `decorFitsSystemWindows = false`, or the window ends at the system bars and the app shows beside it. */
internal actual val fullScreenDialog: DialogProperties = DialogProperties(
    dismissOnBackPress = false,
    dismissOnClickOutside = false,
    usePlatformDefaultWidth = false,
    decorFitsSystemWindows = false,
)

/** ⚠ The dialog has its own window, whose icons are white until told otherwise, whatever the app's are. */
@Composable
internal actual fun DialogBarIcons(lightBackground: Boolean) {
    val view = LocalView.current
    val window = (view.parent as? DialogWindowProvider)?.window ?: return
    SideEffect {
        val controller = WindowCompat.getInsetsController(window, view)
        controller.isAppearanceLightStatusBars = lightBackground
        // ⚠ Nothing is drawn behind the navigation buttons here but the sheet. Android 7 has white ones only.
        controller.isAppearanceLightNavigationBars = lightBackground
    }
}
