package app.tenshu.drive.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID

@Composable
actual fun rememberFileSaver(dialogTitle: String, onFinished: (saved: Boolean?) -> Unit): FileSaver {
    val scope = rememberCoroutineScope()
    val finished by rememberUpdatedState(onFinished)
    return remember(dialogTitle) {
        FileSaver { sourcePath, suggestedName ->
            val dialog = FileDialog(null as Frame?, dialogTitle, FileDialog.SAVE).apply { file = suggestedName }
            dialog.isVisible = true // Blocks until the user answers, pumping events meanwhile.
            val directory = dialog.directory
            val chosen = dialog.file
            dialog.dispose()
            if (directory == null || chosen == null) {
                finished(null)
            } else {
                scope.launch {
                    finished(withContext(Dispatchers.IO) { copyInto(File(sourcePath), File(directory, chosen)) })
                }
            }
        }
    }
}

/**
 * Through a sibling and an atomic move, so a failed copy cannot damage a file being replaced.
 *
 * ⚠ The sibling is created exclusively under a unique name: the folder is the user's, so a fixed name
 * could overwrite a file already there, or collide with a second save to the same place.
 */
internal fun copyInto(source: File, target: File): Boolean {
    val partial = File(target.parentFile, ".tenshu-saving-${UUID.randomUUID()}")
    var created = false
    return try {
        Files.newOutputStream(partial.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { output ->
            created = true
            Files.copy(source.toPath(), output)
        }
        Files.move(
            partial.toPath(),
            target.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE,
        )
        true
    } catch (_: Exception) {
        if (created) partial.delete()
        false
    }
}
