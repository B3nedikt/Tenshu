package app.tenshu.ui.components

import android.os.Build
import android.view.Window
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.core.view.WindowInsetsControllerCompat
import java.util.WeakHashMap

/** One per window, since the bars are the window's. ⚠ Effects run on the main thread, so no lock. */
private val heldByWindow = WeakHashMap<Window, HeldAppearance>()

@Composable
actual fun LightSystemBarIcons() {
    val activity = LocalActivity.current ?: return
    DisposableEffect(activity) {
        val window = activity.window
        val held = heldByWindow.getOrPut(window) { HeldAppearance() }
        held.hold {
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            val statusWas = controller.isAppearanceLightStatusBars
            val navigationWas = controller.isAppearanceLightNavigationBars
            controller.isAppearanceLightStatusBars = false
            // ⚠ Android 8 and 9 draw a white scrim behind the navigation buttons in the light theme, so
            // there they stay as the theme has them.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) controller.isAppearanceLightNavigationBars = false
            val restore = {
                controller.isAppearanceLightStatusBars = statusWas
                controller.isAppearanceLightNavigationBars = navigationWas
            }
            restore
        }
        onDispose { held.release() }
    }
}
