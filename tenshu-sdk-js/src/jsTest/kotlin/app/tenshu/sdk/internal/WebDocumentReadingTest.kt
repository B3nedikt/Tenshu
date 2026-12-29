@file:OptIn(DelicateCoroutinesApi::class)

package app.tenshu.sdk.internal

import app.tenshu.sdk.SdkRuntimeTest
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.promise
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.InMemoryFileDatabase
import org.tenshu.file.proxy.MOVED_WHILE_READ
import org.tenshu.file.proxy.TextExtractors
import org.tenshu.inference.FileTextMatch
import org.tenshu.inference.proxy.DocumentText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * What a browser reads itself, and within what bounds (`drive-content-search.md` §27.7, CS-6b).
 */
class WebDocumentReadingTest : SdkRuntimeTest() {

    /** CS6-D12: the common readers, the very list natives start from, and no PDF or OCR reader. */
    @Test
    fun theReadersAreTheCommonOnes_andNoneTakesAPdf() {
        assertSame(TextExtractors.Default, WebDocumentReading.extractors, "never a list of the web's own")
        assertNull(WebDocumentReading.extractors.forName("statement.pdf"), "a PDF has no reader in a browser")
        // No OCR in a browser: an image is read for its caption alone, the reader every native
        // device runs too, so the layer it publishes is the same (`photos-embedded-captions.md` §9).
        assertEquals("embeddedCaption", WebDocumentReading.extractors.forName("scan.jpg")?.id)
        assertEquals("office", WebDocumentReading.extractors.forName("budget.xlsx")?.id)
        assertEquals("plainText", WebDocumentReading.extractors.forName("notes.txt")?.id)
    }

    /** CS6-D13: an Office file past the browser's cap costs a stat: no byte read, never stamped. */
    @Test
    fun aLargeWorkbook_isLeftToANativeDevice_unread() = GlobalScope.promise {
        JsRuntime.awaitReady()
        val files = CountingFiles()
        files.writeRawByteArray("/big.xlsx", ByteArray((WebDocumentReading.MAX_READ_BYTES + 1).toInt()))
        val office = WebDocumentReading.extractors.forName("big.xlsx")!!
        val read = WebDocumentReading.read(JsRuntime.sessionContext, files, "/big.xlsx", "cid", office, confirm = { _, _, _, _ -> true })
        assertEquals(DocumentText.NoReader, read)
        assertEquals(0, files.reads, "the cap is asked before the read")
    }

    /** ⚠ Against what the reader reads: a long text file is read as its first MiB, as on every device. */
    @Test
    fun aLongTextFile_isStillRead_asItsPrefix() = GlobalScope.promise {
        JsRuntime.awaitReady()
        val files = CountingFiles()
        files.writeRawByteArray("/log.txt", ByteArray((WebDocumentReading.MAX_READ_BYTES + 1).toInt()) { 'a'.code.toByte() })
        val plain = WebDocumentReading.extractors.forName("log.txt")!!
        val read = assertIs<DocumentText.Extracted>(
            WebDocumentReading.read(JsRuntime.sessionContext, files, "/log.txt", "cid", plain, confirm = { _, _, _, _ -> true }),
        )
        assertTrue(read.truncated)
        assertEquals(plain.maxBytes, read.text.length, "the same prefix a native reader keeps")
        assertEquals(FileTextMatch.Sources.TEXT_LAYER, read.source)
    }

    /** The common guard: a file that moved on while it was read is not stamped under the old content. */
    @Test
    fun aFileThatMovedOn_isReadAgainLater_neverStamped() = GlobalScope.promise {
        JsRuntime.awaitReady()
        val files = CountingFiles()
        files.writeRawByteArray("/notes.txt", "the words".encodeToByteArray())
        val plain = WebDocumentReading.extractors.forName("notes.txt")!!
        val read = WebDocumentReading.read(JsRuntime.sessionContext, files, "/notes.txt", "cid", plain, confirm = { _, _, _, _ -> false })
        assertEquals(DocumentText.ReadFailed(MOVED_WHILE_READ), read)
    }

    /** Bytes elsewhere: counted, never fetched. */
    @Test
    fun aFileNotHeldHere_isNotOnDevice() = GlobalScope.promise {
        JsRuntime.awaitReady()
        val plain = WebDocumentReading.extractors.forName("notes.txt")!!
        val read = WebDocumentReading.read(JsRuntime.sessionContext, CountingFiles(), "/notes.txt", "cid", plain, confirm = { _, _, _, _ -> true })
        assertEquals(DocumentText.NotOnDevice, read)
    }

    private class CountingFiles(private val inner: InMemoryFileDatabase = InMemoryFileDatabase()) : FileDatabase by inner {
        var reads = 0
        override fun readBytesRange(filePath: String, offset: Long, length: Int): ByteArray? {
            reads++
            return inner.readBytesRange(filePath, offset, length)
        }
        override fun readBytes(filePath: String) = inner.readBytes(filePath).also { reads++ }
    }
}
