package org.tenshu.file.proxy

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import org.tenshu.core.file.readMediaMetadata

/**
 * The text in an image on Android: a photographed receipt, a screenshot (`drive-content-search.md`
 * CS-5b, §19, §26.7). The desktop reader's twin (`ImageOcrTextExtractor`): the image is decoded,
 * turned upright, drawn on white, made grey with its long edge at most [OcrImages.MAX_EDGE], and
 * read by [ocr] as one page.
 *
 * ⚠⚠ **Only in the OCR set**, as on desktop: no plain extractor claims an image, so a walk without
 * `TEXT_IN_IMAGES` does not list images at all (CS5-D4).
 *
 * ⚠⚠ **Its amounts count only on a receipt** (CS5-D13), via [TextExtraction.Text.mentionsNeedATotal].
 *
 * ⚠⚠ **Upright first** (`ExifUpright`): a phone's camera stores most photos sideways and says so
 * only in EXIF, which `BitmapFactory` ignores. Read as stored, a portrait receipt is all vertical
 * lines.
 *
 * ⚠ It parses files the user did not author, in the proxy: [maxBytes] refuses a larger file, and
 * [OcrImages.MAX_PIXELS] refuses an image whose header declares more pixels before it is decoded.
 * It is then decoded at the smallest power-of-two reduction that still leaves its long edge at
 * least [OcrImages.MAX_EDGE], so a 50-megapixel photo never sits in memory at full size.
 */
class AndroidImageOcrTextExtractor(
    private val ocr: PageOcr,
    override val maxBytes: Int = DEFAULT_MAX_BYTES,
) : TextExtractor {

    /** ⚠ The engine's id is in it: a new engine revision reads every image again. */
    override val id: String = "androidImageOcr-${ocr.id}+layout${OcrLayout.VERSION}"

    override val version: Int = 1

    override val kind: TextKind = TextKind.OCR

    override fun handles(fileName: String): Boolean {
        val extension = fileName.substringAfterLast('.', "").lowercase()
        // ⚠ `BitmapFactory` decodes HEIC from Android 9: claimed before it, a photo would be stamped
        // unreadable for good, and an update to 9 would never read it again.
        if (extension in HEIF && !decodesHeif) return false
        return extension in OcrImages.EXTENSIONS
    }

    override fun extract(bytes: ByteArray, cutShort: Boolean): TextExtraction {
        if (cutShort) return TextExtraction.Failed("larger than the ${maxBytes / (1 shl 20)} MiB this reader takes")
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return TextExtraction.Failed("not a readable image")
            if (bounds.outWidth.toLong() * bounds.outHeight > OcrImages.MAX_PIXELS) {
                return TextExtraction.Failed("more than ${OcrImages.MAX_PIXELS / 1_000_000} megapixels")
            }
            val decoded = BitmapFactory.decodeByteArray(
                bytes,
                0,
                bytes.size,
                BitmapFactory.Options().apply {
                    inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight)
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                },
            ) ?: return TextExtraction.Failed("not a readable image")
            val (width, height, argb) = page(decoded, readMediaMetadata(bytes).orientation)
            val pieces = try {
                ocr.read(width, height, argb)
            } catch (failure: Exception) {
                // ⚠⚠ The ENGINE failed: nothing learned about the image, so never stamped (CS5-D9).
                return TextExtraction.NotNow("text recognition failed: ${failure::class.simpleName}")
            }
            val text = OcrLayout.text(pieces)
            // ⚠ No text is a success with no text, stamped like a blank scan: never OCR text (CS5-D11).
            if (text.isBlank()) return TextExtraction.Text("")
            TextExtraction.Text(text, kind = TextKind.OCR, mentionsNeedATotal = true)
        } catch (failure: Exception) {
            // ⚠ The class only, never the message: a decoder's message can quote the file.
            TextExtraction.Failed("not a readable image: ${failure::class.simpleName}")
        } catch (_: OutOfMemoryError) {
            // As in the PDF reader: the heap may have been full of something else; never stamped.
            TextExtraction.NotNow("out of memory")
        }
    }

    /**
     * [decoded] as the engine reads it: turned upright for [orientation], scaled to at most
     * [OcrImages.MAX_EDGE], drawn on white, grey. [decoded] is recycled.
     */
    private fun page(decoded: Bitmap, orientation: Int?): Triple<Int, Int, IntArray> {
        val turn = ExifUpright.turnFor(orientation)
        val swaps = turn != null && turn.clockwiseDegrees % 180 != 0
        val shownWidth = if (swaps) decoded.height else decoded.width
        val shownHeight = if (swaps) decoded.width else decoded.height
        val scale = OcrImages.scaleFor(shownWidth, shownHeight)
        val width = (shownWidth * scale).toInt().coerceAtLeast(1)
        val height = (shownHeight * scale).toInt().coerceAtLeast(1)
        val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(out)
            canvas.drawColor(Color.WHITE)
            // Stored pixels → shown pixels: mirror and turn about the origin, move back into view,
            // then scale. `postX` applies after what is already in the matrix.
            val matrix = Matrix()
            if (turn != null) {
                if (turn.mirror) matrix.postScale(-1f, 1f)
                matrix.postRotate(turn.clockwiseDegrees.toFloat())
                val corners = floatArrayOf(0f, 0f, decoded.width.toFloat(), decoded.height.toFloat())
                matrix.mapPoints(corners)
                matrix.postTranslate(-minOf(corners[0], corners[2]), -minOf(corners[1], corners[3]))
            }
            matrix.postScale(width.toFloat() / shownWidth, height.toFloat() / shownHeight)
            canvas.drawBitmap(decoded, matrix, Paint(Paint.FILTER_BITMAP_FLAG))
            val argb = IntArray(width * height)
            out.getPixels(argb, 0, width, 0, 0, width, height)
            return Triple(width, height, OcrImages.grey(argb))
        } finally {
            out.recycle()
            decoded.recycle()
        }
    }

    companion object {
        const val DEFAULT_MAX_BYTES: Int = 32 shl 20

        private val HEIF: Set<String> = setOf("heic", "heif")
        private val decodesHeif: Boolean get() = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P

        /**
         * The largest power-of-two reduction that keeps a `width × height` image's long edge at
         * least [OcrImages.MAX_EDGE]: the decoder does the bulk of the shrinking, the draw the rest.
         */
        fun sampleSize(width: Int, height: Int): Int {
            var sample = 1
            while (maxOf(width, height) / (sample * 2) >= OcrImages.MAX_EDGE) sample *= 2
            return sample
        }
    }
}
