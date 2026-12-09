package org.tenshu.file.proxy.jvm

import org.tenshu.file.proxy.OcrLayout
import org.tenshu.file.proxy.PageOcr
import org.tenshu.file.proxy.TextExtraction
import org.tenshu.file.proxy.TextExtractor
import org.tenshu.file.proxy.TextKind
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream

/**
 * The text in an image: a photographed receipt, a screenshot (`drive-content-search.md` CS-5b,
 * §19). The image is decoded, made grey with its long edge at most [MAX_EDGE] pixels, and read by
 * [ocr] as one page.
 *
 * ⚠⚠ **Only in the OCR set.** No plain extractor claims an image, so a walk without
 * `TEXT_IN_IMAGES` does not list images at all, and the switch alone decides whether their pixels
 * are read (CS5-D4).
 *
 * ⚠⚠ **Its amounts count only on a receipt** (CS5-D13): the text of every image is searchable, but
 * its mentions are written only when the rules find a total in it, which [TextExtraction.Text.mentionsNeedATotal]
 * asks of the pass. A price on a shop sign in a holiday photo is not money spent.
 *
 * ⚠ It parses files the user did not author, in the proxy, like the PDF reader: [maxBytes] refuses
 * a larger file, and [MAX_PIXELS] refuses an image whose header declares more pixels before it is
 * decoded, so a hostile header cannot ask for gigabytes.
 */
class ImageOcrTextExtractor internal constructor(
    private val ocr: PageOcr,
    override val maxBytes: Int,
    private val decoder: JvmImageDecoder,
) : TextExtractor {

    constructor(ocr: PageOcr, maxBytes: Int = DEFAULT_MAX_BYTES) : this(ocr, maxBytes, JvmImageDecoder.Default)

    /** ⚠ The engine's id is in it: a new engine revision reads every image again. */
    override val id: String = "imageOcr-${ocr.id}+layout${OcrLayout.VERSION}"

    override val version: Int = 1

    override val kind: TextKind = TextKind.OCR

    override fun handles(fileName: String): Boolean = fileName.substringAfterLast('.', "").lowercase() in EXTENSIONS

    override fun extract(bytes: ByteArray, cutShort: Boolean): TextExtraction {
        if (cutShort) return TextExtraction.Failed("larger than the ${maxBytes / (1 shl 20)} MiB this reader takes")
        return try {
            if (declaredPixels(bytes) > MAX_PIXELS) return TextExtraction.Failed("more than ${MAX_PIXELS / 1_000_000} megapixels")
            val image = decoder.decode(bytes) ?: return TextExtraction.Failed("not a readable image")
            if (image.width.toLong() * image.height > MAX_PIXELS) return TextExtraction.Failed("more than ${MAX_PIXELS / 1_000_000} megapixels")
            val grey = grey(image)
            val pieces = try {
                ocr.read(grey.width, grey.height, grey.getRGB(0, 0, grey.width, grey.height, null, 0, grey.width))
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
            // As in the PDF reader: the heap may have been full of something else.
            TextExtraction.NotNow("out of memory")
        }
    }

    /**
     * The pixel count the image's header declares, without decoding it; `0` when no ImageIO reader
     * knows the format (HEIC: macOS decodes those, in its own process, and the decoded size is
     * checked after).
     */
    private fun declaredPixels(bytes: ByteArray): Long {
        // ⚠ In memory: ImageIO's default caches a stream to a temporary FILE, and these are decrypted bytes.
        val stream = MemoryCacheImageInputStream(ByteArrayInputStream(bytes))
        stream.use {
            val reader = ImageIO.getImageReaders(stream).asSequence().firstOrNull() ?: return 0
            try {
                reader.input = stream
                return reader.getWidth(0).toLong() * reader.getHeight(0)
            } finally {
                reader.dispose()
            }
        }
    }

    /** Grey, long edge at most [MAX_EDGE], never enlarged: what the engine reads. */
    private fun grey(image: BufferedImage): BufferedImage {
        val scale = minOf(1.0, MAX_EDGE / maxOf(image.width, image.height))
        val width = (image.width * scale).toInt().coerceAtLeast(1)
        val height = (image.height * scale).toInt().coerceAtLeast(1)
        val out = BufferedImage(width, height, BufferedImage.TYPE_BYTE_GRAY)
        val graphics = out.createGraphics()
        try {
            // ⚠ On white, as a page is: a new grey image is black, and dark text on a transparent PNG
            // would read as black on black.
            graphics.color = java.awt.Color.WHITE
            graphics.fillRect(0, 0, width, height)
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            graphics.drawImage(image, 0, 0, width, height, null)
        } finally {
            graphics.dispose()
        }
        return out
    }

    companion object {
        /** The camera and screenshot formats. ⚠ No GIF: an animation's frames are not a page. */
        val EXTENSIONS: Set<String> = setOf("jpg", "jpeg", "png", "heic", "heif")

        /** As the PDF reader's page: a receipt's small print stays legible to Vision at this size. */
        const val MAX_EDGE: Double = 3000.0

        /** A 50-megapixel camera's photo fits; an image declaring more is refused before it is decoded. */
        const val MAX_PIXELS: Long = 60_000_000

        const val DEFAULT_MAX_BYTES: Int = 32 shl 20
    }
}
