package org.tenshu.file.proxy.jvm

import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException
import org.apache.pdfbox.text.PDFTextStripper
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
 * ⚠ **A scan has no text layer.** A PDF of page images extracts to nothing, which is a success
 * with no text, and the pass stamps it so it is not parsed again. ⚠ That stamp is also what
 * stands between a scan and OCR (CS-5): the index keeps ONE stamp per content and the extractor
 * set asks the first extractor that claims a name, so OCR for PDFs needs a change to that seam,
 * not just a second extractor.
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
) : TextExtractor {

    override val id: String = "pdfTextLayer"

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
                var page = 1
                while (page <= minOf(pages, maxPages)) {
                    if (nowMillis() - started > budgetMillis) {
                        // ⚠ Out of time before a single page: nothing was learned about this
                        // document (loading it paid for PDFBox's one-off font scan, say), so it
                        // must not be stamped as a document with no text.
                        if (page == 1) return@use TextExtraction.NotNow("out of time before the first page")
                        truncated = true
                        break
                    }
                    stripper.startPage = page
                    stripper.endPage = page
                    text.append(stripper.getText(document))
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
                TextExtraction.Text(text.toString(), truncated)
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

    companion object {
        /** A PDF is held whole in memory to be parsed; this bounds that. */
        const val DEFAULT_MAX_BYTES: Int = 32 shl 20
        const val DEFAULT_MAX_PAGES: Int = 500

        /** The plain-text extractor's own cap, in characters: a megabyte of text is a long book. */
        const val DEFAULT_MAX_CHARS: Int = 1 shl 20
        const val DEFAULT_BUDGET_MILLIS: Long = 20_000
    }
}
