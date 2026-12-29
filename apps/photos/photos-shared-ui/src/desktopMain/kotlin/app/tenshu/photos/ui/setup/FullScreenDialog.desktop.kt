package app.tenshu.photos.ui.setup

import androidx.compose.runtime.Composable
import androidx.compose.ui.window.DialogProperties

internal actual val fullScreenDialog: DialogProperties =
    DialogProperties(usePlatformDefaultWidth = false, dismissOnBackPress = false, dismissOnClickOutside = false)

@Composable
internal actual fun DialogBarIcons(lightBackground: Boolean) = Unit
