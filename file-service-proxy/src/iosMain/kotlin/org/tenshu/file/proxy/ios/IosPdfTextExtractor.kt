@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package org.tenshu.file.proxy.ios

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.autoreleasepool
import kotlinx.cinterop.useContents
import kotlinx.cinterop.usePinned
import org.tenshu.file.proxy.OcrLayout
import org.tenshu.file.proxy.OcrPiece
import org.tenshu.file.proxy.PdfPageText
import org.tenshu.file.proxy.TextExtraction
import org.tenshu.file.proxy.TextExtractor
import org.tenshu.file.proxy.TextKind
import platform.CoreGraphics.CGContextScaleCTM
import platform.CoreGraphics.CGImageRef
import platform.CoreGraphics.CGImageRelease
import platform.Foundation.NSData
import platform.Foundation.NSDate
import platform.Foundation.create
import platform.Foundation.timeIntervalSince1970
import platform.PDFKit.PDFDocument
import platform.PDFKit.PDFPage
import platform.PDFKit.kPDFDisplayBoxCropBox
import kotlin.math.roundToInt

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
 *
 * ⚠ **A scan has no text layer.** With [ocr] (§23, the desktop's CS-5a), each page whose text holds
 * no letter and no digit is drawn grey on white and read by the engine instead, and the document's
 * text is then [TextKind.OCR]. ⚠⚠ Another id with [ocr], the engine's in it: a walk picks this one
 * only while `TEXT_IN_IMAGES` is on, so a scan stamped "no text" by the plain reader is read again
 * once OCR is allowed (CS5-D5).
 */
class IosPdfTextExtractor(
    override val maxBytes: Int = DEFAULT_MAX_BYTES,
    private val maxPages: Int = DEFAULT_MAX_PAGES,
    private val maxChars: Int = DEFAULT_MAX_CHARS,
    private val budgetMillis: Long = DEFAULT_BUDGET_MILLIS,
    private val nowMillis: () -> Long = { (NSDate().timeIntervalSince1970 * 1000).toLong() },
    /** Reads the pages that have no text layer; `null` reads text layers only. */
    private val ocr: IosPageOcr? = null,
    /** At most this many pages of one document are read by [ocr], as on the desktop (§18.2). */
    private val maxOcrPages: Int = DEFAULT_MAX_OCR_PAGES,
    /** [budgetMillis] once a page has been read by [ocr]. */
    private val ocrBudgetMillis: Long = DEFAULT_OCR_BUDGET_MILLIS,
) : TextExtractor {

    /** ⚠ Another id with [ocr], and the engine's in it: see the class note. */
    override val id: String = if (ocr == null) "iosPdfText" else "iosPdfOcr-${ocr.id}+layout${OcrLayout.VERSION}"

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
        var ocrPages = 0
        var readFromPixels = false
        // The text layer's pages alone: what a mixed document's amounts are read from (CS5-D10).
        val layerText = StringBuilder()
        for (index in 0 until minOf(pages, maxPages)) {
            if (nowMillis() - started > (if (ocrPages > 0) ocrBudgetMillis else budgetMillis)) {
                // ⚠ As on the other platforms: out of time before one page is no verdict on the document.
                if (index == 0) return TextExtraction.NotNow("out of time before the first page")
                truncated = true
                break
            }
            val page = document.pageAtIndex(index.toULong())
            val layer = PdfPageText.normalise(autoreleasepool { page?.string.orEmpty() })
            if (ocr != null && page != null && layer.none { it.isLetterOrDigit() }) {
                if (ocrPages >= maxOcrPages) {
                    truncated = true
                    break
                }
                val pieces = try {
                    readPixels(ocr, page)
                } catch (failure: Exception) {
                    // ⚠⚠ The ENGINE failed, which says nothing about the document (CS5-D9): unstamped.
                    return TextExtraction.NotNow("text recognition failed: ${failure::class.simpleName}")
                }
                ocrPages++
                val read = OcrLayout.text(pieces)
                if (read.isNotBlank()) readFromPixels = true
                text.append(read).append('\n')
            } else {
                text.append(layer).append('\n')
                layerText.append(layer).append('\n')
            }
            if (text.length > maxChars) {
                var end = maxChars
                if (text[end - 1].isHighSurrogate()) end--
                text.setLength(end)
                truncated = true
                break
            }
        }
        // ⚠ OCR only when the engine added text: a blank scan is no text, under either reader.
        if (!readFromPixels) return TextExtraction.Text(text.toString(), truncated)
        // ⚠⚠ A document with a text layer anywhere has its amounts read from that layer alone, so a
        // device that reads scans and one that does not write the same rows for it (CS5-D10).
        val hasLayer = layerText.any { it.isLetterOrDigit() }
        return TextExtraction.Text(text.toString(), truncated, TextKind.OCR, mentionText = if (hasLayer) layerText.toString() else null)
    }

    /** [page] read by [ocr]; nothing for a page with no area or one CoreGraphics cannot draw, as on the desktop. */
    private fun readPixels(ocr: IosPageOcr, page: PDFPage): List<OcrPiece> = autoreleasepool {
        val image = render(page) ?: return@autoreleasepool emptyList()
        try {
            ocr.read(image)
        } finally {
            CGImageRelease(image)
        }
    }

    /**
     * [page] grey on white at [OCR_DPI], upright as a viewer shows it, its long edge at most
     * [MAX_OCR_EDGE] pixels; `null` for a page with no area. ⚠⚠ The edge cap is what stops a page
     * that declares itself a metre wide asking for a gigabyte of pixels.
     */
    internal fun render(page: PDFPage): CGImageRef? {
        val (boxWidth, boxHeight) = page.boundsForBox(kPDFDisplayBoxCropBox).useContents { size.width to size.height }
        if (!(boxWidth > 0.0) || !(boxHeight > 0.0)) return null
        // A page turned a quarter is shown, and so read, with its sides swapped.
        val sideways = ((page.rotation % 360 + 360) % 360) / 90 % 2 == 1L
        val (shownWidth, shownHeight) = if (sideways) boxHeight to boxWidth else boxWidth to boxHeight
        val scale = minOf(OCR_DPI / POINTS_PER_INCH, MAX_OCR_EDGE / maxOf(shownWidth, shownHeight))
        val width = (shownWidth * scale).roundToInt().coerceAtLeast(1)
        val height = (shownHeight * scale).roundToInt().coerceAtLeast(1)
        return greyOnWhite(width, height) { context ->
            CGContextScaleCTM(context, scale, scale)
            // PDFKit turns the page and moves the crop box's origin to the context's itself.
            page.drawWithBox(kPDFDisplayBoxCropBox, toContext = context)
        }
    }

    companion object {
        const val DEFAULT_MAX_BYTES: Int = 32 shl 20
        const val DEFAULT_MAX_PAGES: Int = 500
        const val DEFAULT_MAX_CHARS: Int = 1 shl 20
        const val DEFAULT_BUDGET_MILLIS: Long = 20_000

        /** About what a scanner writes, and enough for Vision to read 8-point print. */
        const val OCR_DPI: Double = 200.0
        private const val POINTS_PER_INCH: Double = 72.0

        /** A4 at [OCR_DPI] is 2339 pixels long. */
        const val MAX_OCR_EDGE: Double = 3000.0
        const val DEFAULT_MAX_OCR_PAGES: Int = 30
        const val DEFAULT_OCR_BUDGET_MILLIS: Long = 60_000
    }
}
