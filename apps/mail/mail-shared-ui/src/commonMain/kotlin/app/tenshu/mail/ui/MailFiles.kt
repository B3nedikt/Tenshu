package app.tenshu.mail.ui

/**
 * The two things Mail asks the platform's file dialogs for. ⚠ A seam, not an `expect`: the shell
 * binds it, so a test or a preview can pass one that opens nothing.
 */
interface MailFiles {

    /**
     * Let the user choose a file to attach. `null` if they chose none.
     * @param maxBytes a file larger than this is not read: it comes back [PickedFile.tooLarge].
     */
    suspend fun pick(maxBytes: Long): PickedFile?

    /** Let the user choose where to save [bytes], suggesting [suggestedName]. `false` if they cancelled. */
    suspend fun save(suggestedName: String, bytes: ByteArray): Boolean

    /** Let the user choose a file of mail to import (`.eml` or mbox). `null` if they chose none. */
    suspend fun pickImport(): app.tenshu.mail.data.MailImportSource?
}

class PickedFile(
    val name: String,
    /** May be `""` when the platform cannot tell. */
    val mimeType: String,
    val bytes: ByteArray,
    /** The file was over the limit and was not read; [bytes] is empty. */
    val tooLarge: Boolean = false,
)
