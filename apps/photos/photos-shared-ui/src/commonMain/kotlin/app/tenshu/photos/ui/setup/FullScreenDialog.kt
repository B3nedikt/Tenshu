package app.tenshu.photos.ui.setup

import androidx.compose.runtime.Composable
import androidx.compose.ui.window.DialogProperties

/** A dialog the size of the whole screen that only its own buttons close. */
internal expect val fullScreenDialog: DialogProperties

/** Inside a [fullScreenDialog]: system bar icons that can be read over a [lightBackground] or a dark one. */
@Composable
internal expect fun DialogBarIcons(lightBackground: Boolean)
