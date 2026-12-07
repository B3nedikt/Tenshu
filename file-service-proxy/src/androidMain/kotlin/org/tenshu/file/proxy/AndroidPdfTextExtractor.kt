package org.tenshu.file.proxy

import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.annotation.RequiresApi
import java.io.FileDescriptor

/**
 * The text layer of a PDF on Android 15 and later (`drive-content-search.md` CS-2, §20):
 * `PdfRenderer.Page.getTextContents()`, the framework's own PDF engine, so it adds no bytes to the
 * app.
 *
 * ⚠⚠ **The bytes never touch the disk.** `PdfRenderer` takes a file descriptor, and the bytes
 * here are decrypted content: they go into an anonymous in-memory file (`memfd`), never a file in
 * the cache directory, where a crash would leave them.
 *
 * ⚠ The same caps as the desktop reader (`PdfBoxTextExtractor`), for the same reasons: a file past
 * [maxBytes] is refused, a document past [maxPages] or [maxChars] is indexed up to it and marked
 * truncated, and [budgetMillis] is checked between pages. A page that never finishes is not
 * interrupted.
 *
 * ⚠ Bind it only where [isAvailable]: before Android 15 the call does not exist.
 */
@RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
class AndroidPdfTextExtractor(
    override val maxBytes: Int = DEFAULT_MAX_BYTES,
    private val maxPages: Int = DEFAULT_MAX_PAGES,
    private val maxChars: Int = DEFAULT_MAX_CHARS,
    private val budgetMillis: Long = DEFAULT_BUDGET_MILLIS,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : TextExtractor {

    override val id: String = "androidPdfText"

    /** ⚠ Bump when what this extracts from the same bytes changes: the stamp is what makes a pass re-read. */
    override val version: Int = 1

    override val kind: TextKind = TextKind.TEXT_LAYER

    override fun handles(fileName: String): Boolean = fileName.endsWith(".pdf", ignoreCase = true)

    override fun extract(bytes: ByteArray, cutShort: Boolean): TextExtraction {
        require(maxChars > 0 && maxPages > 0) { "the caps must be positive" }
        if (cutShort) return TextExtraction.Failed("larger than the ${maxBytes / (1 shl 20)} MiB this reader takes")
        val started = nowMillis()
        val inMemory = try {
            inMemory(bytes)
        } catch (failure: Exception) {
            // ⚠ The device's failure, not the file's (no memory for the copy, no descriptor left):
            // stamped as a failure, a readable PDF would never be read again.
            return TextExtraction.NotNow("no room for the bytes: ${failure::class.simpleName}")
        }
        return try {
            inMemory.use { descriptor ->
                PdfRenderer(descriptor).use { renderer ->
                    val pages = renderer.pageCount
                    val text = StringBuilder()
                    var truncated = pages > maxPages
                    for (index in 0 until minOf(pages, maxPages)) {
                        if (nowMillis() - started > budgetMillis) {
                            // ⚠ As on desktop: out of time before one page is no verdict on the document.
                            if (index == 0) return TextExtraction.NotNow("out of time before the first page")
                            truncated = true
                            break
                        }
                        val page = renderer.openPage(index).use { page -> page.textContents.joinToString("\n") { it.text } }
                        text.append(PdfPageText.normalise(page)).append('\n')
                        if (text.length > maxChars) {
                            var end = maxChars
                            if (text[end - 1].isHighSurrogate()) end--
                            text.setLength(end)
                            truncated = true
                            break
                        }
                    }
                    TextExtraction.Text(text.toString(), truncated)
                }
            }
        } catch (_: SecurityException) {
            // What `PdfRenderer` throws for a document that needs a password. Nothing here asks for one.
            TextExtraction.Failed("needs a password")
        } catch (failure: Exception) {
            // ⚠ The class only, never the message: a parser's message can quote the document.
            TextExtraction.Failed("not a readable PDF: ${failure::class.simpleName}")
        } catch (_: OutOfMemoryError) {
            // As on desktop: the heap may have been full of something else; never stamped.
            TextExtraction.NotNow("out of memory")
        }
    }

    /** [bytes] in an anonymous in-memory file, at its start. */
    private fun inMemory(bytes: ByteArray): ParcelFileDescriptor {
        // Close-on-exec: a process started meanwhile must not inherit the decrypted bytes.
        val fd: FileDescriptor = Os.memfd_create("tenshu-pdf", OsConstants.MFD_CLOEXEC)
        try {
            var written = 0
            while (written < bytes.size) written += Os.write(fd, bytes, written, bytes.size - written)
            Os.lseek(fd, 0, OsConstants.SEEK_SET)
            return ParcelFileDescriptor.dup(fd)
        } finally {
            Os.close(fd)
        }
    }

    companion object {
        /** Android 15: where `getTextContents` exists. ⚠ The pre-15 twin is untried (§20). */
        @get:ChecksSdkIntAtLeast(api = Build.VERSION_CODES.VANILLA_ICE_CREAM)
        val isAvailable: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM

        const val DEFAULT_MAX_BYTES: Int = 32 shl 20
        const val DEFAULT_MAX_PAGES: Int = 500
        const val DEFAULT_MAX_CHARS: Int = 1 shl 20
        const val DEFAULT_BUDGET_MILLIS: Long = 20_000
    }
}
