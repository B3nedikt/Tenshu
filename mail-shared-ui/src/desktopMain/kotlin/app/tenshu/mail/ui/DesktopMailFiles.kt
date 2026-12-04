package app.tenshu.mail.ui

import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withContext

/** [MailFiles] over the native AWT file dialogs. ⚠ They are modal and must open on the event thread. */
class DesktopMailFiles : MailFiles {

    override suspend fun pick(maxBytes: Long): PickedFile? {
        val file = withContext(Dispatchers.Swing) {
            FileDialog(null as Frame?, "", FileDialog.LOAD).run {
                isVisible = true
                val name = file ?: return@run null
                File(directory, name)
            }
        } ?: return null
        return withContext(Dispatchers.IO) {
            if (!file.isFile) return@withContext null
            // ⚠ The size is checked before a byte is read: the limit is also what keeps a
            // mistaken click on a disk image from being loaded into memory.
            if (file.length() > maxBytes) return@withContext PickedFile(file.name, "", ByteArray(0), tooLarge = true)
            val mimeType = runCatching { Files.probeContentType(file.toPath()) }.getOrNull().orEmpty()
            PickedFile(file.name, mimeType, file.readBytes())
        }
    }

    override suspend fun save(suggestedName: String, bytes: ByteArray): Boolean {
        val target = withContext(Dispatchers.Swing) {
            FileDialog(null as Frame?, "", FileDialog.SAVE).run {
                // ⚠ The name is a contact's: only its last path segment is ever suggested.
                file = File(suggestedName).name
                isVisible = true
                val name = file ?: return@run null
                File(directory, name)
            }
        } ?: return false
        withContext(Dispatchers.IO) { target.writeBytes(bytes) }
        return true
    }
}
