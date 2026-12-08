package app.tenshu.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue

/** Linux: the portal's preference when it states one; otherwise, and elsewhere, Compose's own reading. */
@Composable
actual fun systemInDarkTheme(): Boolean {
    val fallback = isSystemInDarkTheme()
    if (!LinuxColorScheme.isLinux) return fallback
    val portal by LinuxColorScheme.prefersDark.collectAsState()
    return portal ?: fallback
}
