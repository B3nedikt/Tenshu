package app.tenshu.drive.ui.common

import androidx.compose.runtime.Composable

/**
 * The system's "save as" for a file already on disk: the Storage Access Framework on Android, a
 * native save dialog on desktop. The copy runs off the main thread in fixed-size buffers, so the
 * file's size never decides how much memory it takes.
 */
class FileSaver(val save: (sourcePath: String, suggestedName: String) -> Unit)

/**
 * @param dialogTitle the window title where the platform shows one.
 * @param onFinished `true` when saved, `false` when the copy failed (and nothing partial is left at
 *   the destination), `null` when the user cancelled.
 */
@Composable
expect fun rememberFileSaver(dialogTitle: String, onFinished: (saved: Boolean?) -> Unit): FileSaver
