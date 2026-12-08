package app.tenshu.timeline.ui

import androidx.compose.runtime.Composable
import app.tenshu.timeline.shared.resources.Res
import app.tenshu.timeline.shared.resources.timeline_desktop_menu_file
import app.tenshu.timeline.shared.resources.timeline_desktop_menu_import
import org.jetbrains.compose.resources.stringResource

/** The desktop shell's File-menu labels, localised. */
data class DesktopMenuLabels(val file: String, val importTimeline: String)

/**
 * Resolved here because `Res` is internal to this module and `:timeline-desktop` cannot name it.
 */
@Composable
fun desktopMenuLabels(): DesktopMenuLabels = DesktopMenuLabels(
    file = stringResource(Res.string.timeline_desktop_menu_file),
    importTimeline = stringResource(Res.string.timeline_desktop_menu_import),
)
