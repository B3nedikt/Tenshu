package app.tenshu.mail.ui

import app.tenshu.mail.data.MailImportSource
import org.tenshu.mail.mime.ThunderbirdIndex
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

    override suspend fun pickImport(): MailImportSource? {
        val file = withContext(Dispatchers.Swing) {
            FileDialog(null as Frame?, "", FileDialog.LOAD).run {
                isVisible = true
                val name = file ?: return@run null
                File(directory, name)
            }
        } ?: return null
        // Apple Mail exports a mailbox as a folder `Name.mbox` holding the file `mbox`.
        val mbox = withContext(Dispatchers.IO) { if (file.isDirectory) File(file, "mbox").takeIf { it.isFile } else file.takeIf { it.isFile } }
        return mbox?.let(::FileImportSource)
    }

    /** [file], read in chunks off the event thread: an export may be many gigabytes. */
    private class FileImportSource(private val file: File) : MailImportSource {
        /** Thunderbird keeps its IMAP accounts' offline stores under the profile's `ImapMail`. */
        override val isServerCopy: Boolean =
            generateSequence(file.absoluteFile.parentFile) { it.parentFile }.any { it.name == "ImapMail" }

        /** Thunderbird keeps a folder's index beside its file, named as the file with `.msf` added. */
        override suspend fun readIndex(): ByteArray? = withContext(Dispatchers.IO) {
            val index = File(file.path + ".msf")
            runCatching {
                index.takeIf { it.isFile && it.length() <= ThunderbirdIndex.MAX_BYTES }?.readBytes()
            }.getOrNull()
        }

        override suspend fun read(onChunk: suspend (chunk: ByteArray, length: Int) -> Unit) {
            val buffer = ByteArray(CHUNK)
            withContext(Dispatchers.IO) { file.inputStream() }.use { stream ->
                while (true) {
                    val read = withContext(Dispatchers.IO) { stream.read(buffer) }
                    if (read < 0) break
                    if (read > 0) onChunk(buffer, read)
                }
            }
        }

        private companion object {
            const val CHUNK = 256 * 1024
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
