@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package org.tenshu.file.proxy.ios

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.autoreleasepool
import kotlinx.cinterop.usePinned
import org.tenshu.file.proxy.PdfPageText
import org.tenshu.file.proxy.TextExtraction
import org.tenshu.file.proxy.TextExtractor
import org.tenshu.file.proxy.TextKind
import platform.Foundation.NSData
import platform.Foundation.NSDate
import platform.Foundation.create
import platform.Foundation.timeIntervalSince1970
import platform.PDFKit.PDFDocument

/**
 * The text layer of a PDF on iOS (`drive-content-search.md` §21): PDFKit's `PDFPage.string`, the
 * engine the system already ships, so it adds no bytes to the app.
 *
 * ⚠⚠ **The bytes never touch the disk.** `PDFDocument(data:)` reads from memory; nothing is
 * written to a temporary file.
 *
 * ⚠ The caps of the other readers (`PdfBoxTextExtractor`, `AndroidPdfTextExtractor`): a file past
 * [maxBytes] is refused, a document past [maxPages] or [maxChars] is indexed up to it and marked
 * truncated, and [budgetMillis] is checked between pages. A page that never finishes is not
 * interrupted.
 */
class IosPdfTextExtractor(
    override val maxBytes: Int = DEFAULT_MAX_BYTES,
    private val maxPages: Int = DEFAULT_MAX_PAGES,
    private val maxChars: Int = DEFAULT_MAX_CHARS,
    private val budgetMillis: Long = DEFAULT_BUDGET_MILLIS,
    private val nowMillis: () -> Long = { (NSDate().timeIntervalSince1970 * 1000).toLong() },
) : TextExtractor {

    override val id: String = "iosPdfText"

    /** ⚠ Bump when what this extracts from the same bytes changes: the stamp is what makes a pass re-read. */
    override val version: Int = 1

    override val kind: TextKind = TextKind.TEXT_LAYER

    override fun handles(fileName: String): Boolean = fileName.endsWith(".pdf", ignoreCase = true)

    override fun extract(bytes: ByteArray, cutShort: Boolean): TextExtraction {
        require(maxChars > 0 && maxPages > 0) { "the caps must be positive" }
        if (cutShort) return TextExtraction.Failed("larger than the ${maxBytes / (1 shl 20)} MiB this reader takes")
        if (bytes.isEmpty()) return TextExtraction.Failed("not a readable PDF: empty")
        val started = nowMillis()
        return autoreleasepool {
            val data = bytes.usePinned { NSData.create(bytes = it.addressOf(0), length = bytes.size.toULong()) }
            // ⚠⚠ PDFKit answers nil for bytes that are not a PDF, and Kotlin's constructor turns that
            // nil into a NullPointerException: caught here, it is the answer "not a PDF".
            val document: PDFDocument? = try {
                PDFDocument(data = data)
            } catch (_: NullPointerException) {
                null
            }
            when {
                document == null -> TextExtraction.Failed("not a readable PDF")
                // A document an empty password opens is unlocked already; nothing here asks for one.
                document.isLocked() -> TextExtraction.Failed("needs a password")
                else -> read(document, started)
            }
        }
    }

    private fun read(document: PDFDocument, started: Long): TextExtraction {
        val pages = document.pageCount.toInt()
        val text = StringBuilder()
        var truncated = pages > maxPages
        for (index in 0 until minOf(pages, maxPages)) {
            if (nowMillis() - started > budgetMillis) {
                // ⚠ As on the other platforms: out of time before one page is no verdict on the document.
                if (index == 0) return TextExtraction.NotNow("out of time before the first page")
                truncated = true
                break
            }
            val page = autoreleasepool { document.pageAtIndex(index.toULong())?.string.orEmpty() }
            text.append(PdfPageText.normalise(page)).append('\n')
            if (text.length > maxChars) {
                var end = maxChars
                if (text[end - 1].isHighSurrogate()) end--
                text.setLength(end)
                truncated = true
                break
            }
        }
        return TextExtraction.Text(text.toString(), truncated)
    }

    companion object {
        const val DEFAULT_MAX_BYTES: Int = 32 shl 20
        const val DEFAULT_MAX_PAGES: Int = 500
        const val DEFAULT_MAX_CHARS: Int = 1 shl 20
        const val DEFAULT_BUDGET_MILLIS: Long = 20_000
    }
}
