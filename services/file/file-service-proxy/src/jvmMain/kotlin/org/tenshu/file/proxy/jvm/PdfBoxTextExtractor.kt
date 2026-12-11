package org.tenshu.file.proxy.jvm

import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException
import org.apache.pdfbox.rendering.ImageType
import org.apache.pdfbox.rendering.PDFRenderer
import org.apache.pdfbox.text.PDFTextStripper
import org.tenshu.file.proxy.OcrLayout
import org.tenshu.file.proxy.PageOcr
import org.tenshu.file.proxy.TextExtraction
import org.tenshu.file.proxy.TextExtractor
import org.tenshu.file.proxy.TextKind

/**
 * The text layer of a PDF, read with PDFBox (`drive-content-search.md` CS-D4, CS-2) — the desktop
 * reader. PDFBox is pure JVM and already here for rendering, so this costs no dependency and runs
 * wherever the desktop app does.
 *
 * ⚠⚠ **It parses files the user did not author, inside the proxy process** (CS-D3). Three budgets.
 * ⚠ They bound what is KEPT and how long a document of many pages may take; they do not bound
 * the memory or the time one page can demand — a page is decoded whole before any check runs, and
 * a compressed stream can expand a thousandfold. Real containment needs a separate process.
 *  - [maxBytes] — a PDF cannot be parsed from a prefix (its cross-reference table is at the end),
 *    so a file past the cap is **refused**, not truncated;
 *  - [maxPages] and [maxChars] — a document past either is indexed up to it and marked truncated;
 *  - [budgetMillis] — checked between pages, so a document of slow pages stops at the budget.
 *    ⚠ A single page that never finishes is NOT interrupted: PDFBox offers no cancellation inside
 *    a page, and stopping it needs a thread this seam does not own.
 *
 * ⚠ **A scan has no text layer.** Without [ocr] a PDF of page images extracts to nothing, which is a
 * success with no text, and the pass stamps it so it is not parsed again. With [ocr] (CS-5a, §18),
 * each page whose text layer holds no letter and no digit is rendered and read by the engine
 * instead, and the document's text is then [TextKind.OCR]. ⚠⚠ The two are different extractors
 * with different ids: a walk picks this one with [ocr] only while `TEXT_IN_IMAGES` is on, so a scan
 * stamped "no text" by the plain reader is read again once OCR is allowed (CS5-D5).
 *
 * ⚠ An encrypted PDF that opens with the empty user password is read like any other; one that
 * needs a password is refused. Nothing here ever asks for one.
 */
class PdfBoxTextExtractor(
    override val maxBytes: Int = DEFAULT_MAX_BYTES,
    private val maxPages: Int = DEFAULT_MAX_PAGES,
    private val maxChars: Int = DEFAULT_MAX_CHARS,
    private val budgetMillis: Long = DEFAULT_BUDGET_MILLIS,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    /** Reads the pages that have no text layer; `null` reads text layers only. */
    private val ocr: PageOcr? = null,
    /** At most this many pages of one document are read by [ocr]: about a second each (§18.2). */
    private val maxOcrPages: Int = DEFAULT_MAX_OCR_PAGES,
    /** [budgetMillis] once a page has been read by [ocr]. */
    private val ocrBudgetMillis: Long = DEFAULT_OCR_BUDGET_MILLIS,
) : TextExtractor {

    /** ⚠ Another id with [ocr], and the engine's in it: see the class note. */
    override val id: String = if (ocr == null) "pdfTextLayer" else "pdfOcr-${ocr.id}+layout${OcrLayout.VERSION}"

    /**
     * ⚠ Bump when what this extracts from the same bytes changes: the stamp is what makes a pass
     * re-read. ⚠⚠ **That includes the caps.** They are not part of the stamp, so a PDF refused or
     * truncated under one cap stays stamped current when the cap is raised, until this moves.
     */
    override val version: Int = 2 // 2: `\n` line breaks on every platform (Windows gave `\r\n`)

    override val kind: TextKind = TextKind.TEXT_LAYER

    override fun handles(fileName: String): Boolean = fileName.endsWith(".pdf", ignoreCase = true)

    override fun extract(bytes: ByteArray, cutShort: Boolean): TextExtraction {
        require(maxChars > 0 && maxPages > 0) { "the caps must be positive" }
        if (cutShort) return TextExtraction.Failed("larger than the ${maxBytes / (1 shl 20)} MiB this reader takes")
        val started = nowMillis()
        return try {
            Loader.loadPDF(bytes).use { document ->
                val pages = document.numberOfPages
                // `\n`, not the platform's separator: Windows would give `\r\n`, shifting every offset the
                // index and its snippets work from, so one PDF would read differently per platform.
                // ⚠ Both: `pageEnd` copies the platform separator when the stripper is made, and setting
                // `lineSeparator` afterwards does not change it.
                val stripper = PDFTextStripper().apply {
                    sortByPosition = true
                    lineSeparator = "\n"
                    pageEnd = "\n"
                }
                val text = StringBuilder()
                var truncated = pages > maxPages
                var ocrPages = 0
                var readFromPixels = false
                // The text layer's pages alone: what a mixed document's amounts are read from (CS5-D10).
                val layerText = StringBuilder()
                val renderer by lazy { PDFRenderer(document) }
                var page = 1
                while (page <= minOf(pages, maxPages)) {
                    if (nowMillis() - started > (if (ocrPages > 0) ocrBudgetMillis else budgetMillis)) {
                        // ⚠ Out of time before a single page: nothing was learned about this
                        // document (loading it paid for PDFBox's one-off font scan, say), so it
                        // must not be stamped as a document with no text.
                        if (page == 1) return@use TextExtraction.NotNow("out of time before the first page")
                        truncated = true
                        break
                    }
                    stripper.startPage = page
                    stripper.endPage = page
                    val layer = stripper.getText(document)
                    if (ocr != null && layer.none { it.isLetterOrDigit() }) {
                        if (ocrPages >= maxOcrPages) {
                            truncated = true
                            break
                        }
                        val pieces = try {
                            // ⚠ A page the renderer cannot draw is a page with no text, as one with no
                            // area is: the rest of the document, its text layer too, is still read.
                            val image = try {
                                render(renderer, document, page - 1)
                            } catch (_: Exception) {
                                null
                            }
                            if (image == null) {
                                emptyList()
                            } else {
                                ocr.read(image.width, image.height, image.getRGB(0, 0, image.width, image.height, null, 0, image.width))
                            }
                        } catch (failure: Exception) {
                            // ⚠⚠ The ENGINE failed, which says nothing about the document (CS5-D9):
                            // unstamped, never the `Failed` the catch below would stamp.
                            return@use TextExtraction.NotNow("text recognition failed: ${failure::class.simpleName}")
                        }
                        ocrPages++
                        val read = OcrLayout.text(pieces)
                        if (read.isNotBlank()) readFromPixels = true
                        text.append(read).append('\n')
                    } else {
                        text.append(layer)
                        layerText.append(layer)
                    }
                    if (text.length > maxChars) {
                        // ⚠ Not inside a surrogate pair: the index stores what it is given.
                        var end = maxChars
                        if (end < text.length && text[end - 1].isHighSurrogate()) end--
                        text.setLength(end)
                        truncated = true
                        break
                    }
                    page++
                }
                // ⚠ OCR only when the engine added text: a blank scan is no text, under either reader.
                if (!readFromPixels) return@use TextExtraction.Text(text.toString(), truncated)
                // ⚠⚠ A document with a text layer anywhere has its amounts read from that layer alone,
                // so a device that reads scans and one that does not write the same rows for it, and
                // neither replaces the other's (CS5-D10). A scan with no text layer has them from OCR.
                val hasLayer = layerText.any { it.isLetterOrDigit() }
                TextExtraction.Text(text.toString(), truncated, TextKind.OCR, mentionText = if (hasLayer) layerText.toString() else null)
            }
        } catch (_: InvalidPasswordException) {
            TextExtraction.Failed("needs a password")
        } catch (failure: Exception) {
            // ⚠ The class only, never the message: a parser's message can quote the document.
            TextExtraction.Failed("not a readable PDF: ${failure::class.simpleName}")
        } catch (_: OutOfMemoryError) {
            // ⚠ The one Error caught, on purpose: a hostile or enormous PDF asks for memory the
            // pass must refuse rather than die of. Everything else that is an Error propagates.
            // ⚠⚠ `NotNow`, not `Failed`: the heap may have been full of something else, and
            // `Failed` would stamp a perfectly readable document as unreadable for good. The cost
            // is that a PDF which can never fit is tried again on every pass.
            TextExtraction.NotNow("out of memory")
        }
    }

    /**
     * Page [index] in grey at [OCR_DPI], its long edge at most [MAX_OCR_EDGE] pixels; `null` for a
     * page with no area. ⚠⚠ The edge cap is what stops a page that declares itself a metre wide
     * asking for a gigabyte of pixels.
     */
    private fun render(renderer: PDFRenderer, document: PDDocument, index: Int): java.awt.image.BufferedImage? {
        val box = document.getPage(index).cropBox
        val longEdgePoints = maxOf(box.width, box.height)
        if (!(longEdgePoints > 0f) || !(minOf(box.width, box.height) > 0f)) return null
        val scale = minOf(OCR_DPI / POINTS_PER_INCH, MAX_OCR_EDGE / longEdgePoints)
        return renderer.renderImage(index, scale, ImageType.GRAY)
    }

    companion object {
        /** One copy for every platform's readers: [org.tenshu.file.proxy.OcrImages]. */
        const val OCR_DPI: Float = org.tenshu.file.proxy.OcrImages.OCR_DPI
        private const val POINTS_PER_INCH: Float = 72f
        const val MAX_OCR_EDGE: Float = org.tenshu.file.proxy.OcrImages.MAX_EDGE.toFloat()
        const val DEFAULT_MAX_OCR_PAGES: Int = org.tenshu.file.proxy.OcrImages.MAX_OCR_PAGES
        const val DEFAULT_OCR_BUDGET_MILLIS: Long = org.tenshu.file.proxy.OcrImages.OCR_BUDGET_MILLIS

        /** A PDF is held whole in memory to be parsed; this bounds that. */
        const val DEFAULT_MAX_BYTES: Int = 32 shl 20
        const val DEFAULT_MAX_PAGES: Int = 500

        /** The plain-text extractor's own cap, in characters: a megabyte of text is a long book. */
        const val DEFAULT_MAX_CHARS: Int = 1 shl 20
        const val DEFAULT_BUDGET_MILLIS: Long = 20_000
    }
}
