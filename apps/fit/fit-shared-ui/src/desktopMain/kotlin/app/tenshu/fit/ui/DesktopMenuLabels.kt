package app.tenshu.fit.ui

import androidx.compose.runtime.Composable
import app.tenshu.fit.shared.resources.Res
import app.tenshu.fit.shared.resources.fit_desktop_menu_file
import app.tenshu.fit.shared.resources.fit_desktop_menu_import
import org.jetbrains.compose.resources.stringResource

/** The desktop shell's File-menu labels, localised. */
data class DesktopMenuLabels(val file: String, val importFile: String)

/**
 * Resolved here because `Res` is internal to this module and `:fit-desktop` cannot name it.
 */
@Composable
fun desktopMenuLabels(): DesktopMenuLabels = DesktopMenuLabels(
    file = stringResource(Res.string.fit_desktop_menu_file),
    importFile = stringResource(Res.string.fit_desktop_menu_import),
)
