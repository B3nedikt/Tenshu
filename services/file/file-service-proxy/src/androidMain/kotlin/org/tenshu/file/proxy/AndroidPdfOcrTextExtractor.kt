package org.tenshu.file.proxy

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.FileDescriptor

/**
 * A PDF on Android with its scanned pages read from pixels (`drive-content-search.md` CS-5a, §18,
 * §26.7): the twin of the desktop's `PdfBoxTextExtractor(ocr = …)`. Each page whose text layer holds
 * no letter and no digit is rendered by the framework's `PdfRenderer` and read by [ocr]; the document's
 * text is then [TextKind.OCR].
 *
 * ⚠⚠ **It replaces [AndroidPdfTextExtractor] while `TEXT_IN_IMAGES` is on**, so it reads the text
 * layer too: on Android 15 and later with `getTextContents`, exactly as that reader does. ⚠⚠ Before
 * 15 that call does not exist, so every page counts as a scan and is read from pixels, up to
 * [maxOcrPages] (CS5-D27): the first way Android 14 and earlier read a PDF at all, and a born-digital
 * PDF there is read by the model, not from its text.
 *
 * ⚠⚠ **A document with a text layer anywhere has its amounts read from that layer alone** (CS5-D10),
 * as on desktop, so a phone and a computer write the same rows for it.
 *
 * ⚠⚠ **The bytes never touch the disk**: an anonymous in-memory file, as in [AndroidPdfTextExtractor].
 * `memfd_create` exists from Android 11, so ⚠⚠ **bind it only where [isAvailable]**: below that a
 * PDF would throw `NoSuchMethodError`, which no catch here takes, and Android 7–10 read no PDF at all.
 *
 * ⚠ A page is rendered on white at [OcrImages.OCR_DPI], its long edge at most [OcrImages.MAX_EDGE]:
 * `PdfRenderer` draws only the page's own marks, and a page that declares itself a metre wide must
 * not ask for a gigabyte.
 */
@androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
class AndroidPdfOcrTextExtractor(
    private val ocr: PageOcr,
    override val maxBytes: Int = AndroidPdfTextExtractor.DEFAULT_MAX_BYTES,
    private val maxPages: Int = AndroidPdfTextExtractor.DEFAULT_MAX_PAGES,
    private val maxChars: Int = AndroidPdfTextExtractor.DEFAULT_MAX_CHARS,
    private val budgetMillis: Long = AndroidPdfTextExtractor.DEFAULT_BUDGET_MILLIS,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val maxOcrPages: Int = OcrImages.MAX_OCR_PAGES,
    private val ocrBudgetMillis: Long = OcrImages.OCR_BUDGET_MILLIS,
    /** Whether the text layer can be read here: Android 15 and later. */
    private val readsTextLayer: Boolean = AndroidPdfTextExtractor.isAvailable,
) : TextExtractor {

    /**
     * ⚠ The engine's id is in it, and whether the layer was read: a phone that moves to Android 15
     * reads its PDFs again, now from their text where they have one.
     */
    override val id: String = "androidPdfOcr${if (readsTextLayer) "" else "-pixelsOnly"}-${ocr.id}+layout${OcrLayout.VERSION}"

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
            return TextExtraction.NotNow("no room for the bytes: ${failure::class.simpleName}")
        }
        return try {
            inMemory.use { descriptor ->
                PdfRenderer(descriptor).use { renderer -> read(renderer, started) }
            }
        } catch (_: SecurityException) {
            TextExtraction.Failed("needs a password")
        } catch (failure: Exception) {
            // ⚠ The class only, never the message: a parser's message can quote the document.
            TextExtraction.Failed("not a readable PDF: ${failure::class.simpleName}")
        } catch (_: OutOfMemoryError) {
            TextExtraction.NotNow("out of memory")
        }
    }

    private fun read(renderer: PdfRenderer, started: Long): TextExtraction {
        val pages = renderer.pageCount
        val text = StringBuilder()
        val layerText = StringBuilder()
        var truncated = pages > maxPages
        var ocrPages = 0
        var readFromPixels = false
        for (index in 0 until minOf(pages, maxPages)) {
            if (nowMillis() - started > (if (ocrPages > 0) ocrBudgetMillis else budgetMillis)) {
                if (index == 0) return TextExtraction.NotNow("out of time before the first page")
                truncated = true
                break
            }
            val pageText: String = renderer.openPage(index).use { page ->
                val layer = if (readsTextLayer) PdfPageText.normalise(layerOf(page)) + "\n" else ""
                if (layer.any { it.isLetterOrDigit() }) {
                    layerText.append(layer)
                    return@use layer
                }
                if (ocrPages >= maxOcrPages) {
                    truncated = true
                    return@use null
                }
                // ⚠ A page the renderer cannot draw, or one with no area, is a page with no text.
                val pixels = try {
                    render(page)
                } catch (_: Exception) {
                    null
                }
                val pieces = if (pixels == null) {
                    emptyList()
                } else {
                    try {
                        ocr.read(pixels.width, pixels.height, pixels.argb)
                    } catch (failure: Exception) {
                        // ⚠⚠ The ENGINE failed, which says nothing about the document (CS5-D9).
                        return TextExtraction.NotNow("text recognition failed: ${failure::class.simpleName}")
                    }
                }
                ocrPages++
                val read = OcrLayout.text(pieces)
                if (read.isNotBlank()) readFromPixels = true
                read + "\n"
            } ?: break
            text.append(pageText)
            if (text.length > maxChars) {
                var end = maxChars
                if (text[end - 1].isHighSurrogate()) end--
                text.setLength(end)
                truncated = true
                break
            }
        }
        if (!readFromPixels) return TextExtraction.Text(text.toString(), truncated)
        val hasLayer = layerText.any { it.isLetterOrDigit() }
        return TextExtraction.Text(text.toString(), truncated, TextKind.OCR, mentionText = if (hasLayer) layerText.toString() else null)
    }

    private fun layerOf(page: PdfRenderer.Page): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) page.textContents.joinToString("\n") { it.text } else ""

    private class Pixels(val width: Int, val height: Int, val argb: IntArray)

    /** The page grey on white at [OcrImages.OCR_DPI], long edge capped; `null` for a page with no area. */
    private fun render(page: PdfRenderer.Page): Pixels? {
        // `width`/`height` are in points, 72 to the inch.
        val size = renderSize(page.width, page.height) ?: return null
        val bitmap = Bitmap.createBitmap(size[0], size[1], Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.WHITE)
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            val argb = IntArray(size[0] * size[1])
            bitmap.getPixels(argb, 0, size[0], 0, 0, size[0], size[1])
            return Pixels(size[0], size[1], OcrImages.grey(argb))
        } finally {
            bitmap.recycle()
        }
    }

    /** [bytes] in an anonymous in-memory file, at its start. */
    private fun inMemory(bytes: ByteArray): ParcelFileDescriptor {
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
        /** Android 11: where `memfd_create` exists. */
        @get:androidx.annotation.ChecksSdkIntAtLeast(api = Build.VERSION_CODES.R)
        val isAvailable: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

        /**
         * The pixel size a `widthPoints × heightPoints` page is read at: [OcrImages.OCR_DPI], its long
         * edge at most [OcrImages.MAX_EDGE]; `null` for a page with no area.
         */
        fun renderSize(widthPoints: Int, heightPoints: Int): IntArray? {
            if (widthPoints <= 0 || heightPoints <= 0) return null
            val scale = minOf(OcrImages.OCR_DPI / 72.0, OcrImages.MAX_EDGE.toDouble() / maxOf(widthPoints, heightPoints))
            return intArrayOf((widthPoints * scale).toInt().coerceAtLeast(1), (heightPoints * scale).toInt().coerceAtLeast(1))
        }
    }
}
