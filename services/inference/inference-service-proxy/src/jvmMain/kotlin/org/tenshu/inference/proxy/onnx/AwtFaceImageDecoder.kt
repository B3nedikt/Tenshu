package org.tenshu.inference.proxy.onnx

import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import javax.imageio.ImageReader
import javax.imageio.stream.ImageInputStream
import javax.imageio.stream.MemoryCacheImageInputStream
import org.tenshu.inference.proxy.vision.FaceImage
import org.tenshu.inference.proxy.vision.FaceImageDecoder
import org.tenshu.inference.proxy.vision.faceDecodeEdge
import org.tenshu.inference.proxy.vision.orient

/**
 * The upright decode on a desktop without Apple's Vision — Windows, Linux, and a Mac without the FFM
 * bridge (`photos-ai-windows.md` A1/A2): `javax.imageio`, bounded by [faceDecodeEdge], drawn into
 * sRGB over white, then turned by [orient].
 *
 * The orientation is the caller's when it names one (1–8; a preview carries none), else
 * [orientationOf] over the bytes. ⚠ Injected rather than read here, so this module takes no
 * dependency on the file service's EXIF reader; a reader that throws or answers `null` is "upright".
 *
 * ⚠⚠ The read is bounded, the downscale filtered. A full-size decode of a 50 MP photo is hundreds of
 * MB, so the reader subsamples ([sourceSubsampling]) — but `setSourceSubsampling` picks pixels
 * without filtering them, and turned 1 px stripes into a solid black thumbnail rung
 * (`JvmImageDecoder`'s warning). So it subsamples only while the decoded long side stays at least
 * [DECODED_TO_TARGET] times the target edge, and the rest is halved bilinear while the half still
 * covers the target, then drawn once bilinear to it, so each of those steps averages its source.
 * An image that still does not fit in memory is `null`, like bytes that are not an image.
 *
 * ⚠ The bytes are decrypted content: they are read from an in-memory stream, never a temporary file
 * (`ImageIO.read(InputStream)` caches to one by default).
 *
 * ⚠ `javax.imageio` reads JPEG, PNG, BMP and GIF, not HEIC. What it cannot read goes to [fallback] — on
 * Windows WIC, which reads HEIC with the Store's extensions (`photos-ai-windows.md` A4) — decoded at
 * [faceDecodeEdge] by that codec's own filter; without one, a HEIC answers `null` like any bytes that are
 * not an image. ⚠ The resampler is not Android's or macOS's, so the vectors are not comparable across
 * devices — tolerable because pet templates stay device-local.
 */
class AwtFaceImageDecoder(
    private val orientationOf: (ByteArray) -> Int?,
    private val fallback: PlatformImageFallback? = null,
) : FaceImageDecoder {

    override fun decodeUpright(bytes: ByteArray, orientation: Int?): FaceImage? {
        if (orientation != null && orientation !in 1..8) return null
        val decoded: Decoded = read(bytes) ?: return decodeByFallback(bytes, orientation)
        val stored: FaceImage = bounded(decoded) ?: return null
        val turn: Int = orientation ?: runCatching { orientationOf(bytes) }.getOrNull()?.takeIf { it in 1..8 } ?: 1
        return if (turn == 1) stored else orient(stored, turn)
    }

    /**
     * ⚠⚠ Turned by the orientation the platform decoder reports, never by [orientationOf]: WIC applies a
     * HEIC's own `irot` and answers 1, while the EXIF inside an iPhone HEIC still says 6 — reading the tag
     * here would turn every portrait photograph twice. A caller's explicit [orientation] still wins.
     */
    private fun decodeByFallback(bytes: ByteArray, orientation: Int?): FaceImage? {
        val raster: PlatformRaster = fallback
            ?.let { runCatching { it.decode(bytes, ::faceDecodeEdge) }.getOrNull() }
            ?: return null
        val stored = FaceImage(raster.width, raster.height, raster.argb)
        val turn: Int = orientation ?: raster.orientation?.takeIf { it in 1..8 } ?: 1
        return if (turn == 1) stored else orient(stored, turn)
    }

    /** A read: the pixels as decoded (possibly subsampled), and the image's own full size. */
    private class Decoded(val image: BufferedImage, val width: Int, val height: Int)

    private fun read(bytes: ByteArray): Decoded? {
        val input: ImageInputStream = MemoryCacheImageInputStream(ByteArrayInputStream(bytes))
        try {
            val readers: Iterator<ImageReader> = ImageIO.getImageReaders(input)
            if (!readers.hasNext()) return null
            val reader: ImageReader = readers.next()
            try {
                reader.setInput(input, true, true)
                val width: Int = reader.getWidth(0)
                val height: Int = reader.getHeight(0)
                if (width <= 0 || height <= 0) return null
                val param = reader.defaultReadParam
                val step: Int = sourceSubsampling(width, height)
                if (step > 1) param.setSourceSubsampling(step, step, 0, 0)
                return Decoded(reader.read(0, param), width, height)
            } finally {
                reader.dispose()
            }
        } catch (e: Exception) {
            // A malformed payload can throw out of a reader rather than answering null: both are "not an image".
            return null
        } catch (e: OutOfMemoryError) {
            // An image too large for this heap even subsampled: not one this device can index.
            return null
        } finally {
            // A reader never closes its input, so this is the only close.
            runCatching { input.close() }
        }
    }

    /** [decoded] at [faceDecodeEdge] on its long side, packed sRGB ARGB (opaque), or `null` when out of memory. */
    private fun bounded(decoded: Decoded): FaceImage? {
        val long: Int = maxOf(decoded.width, decoded.height)
        val edge: Int = faceDecodeEdge(decoded.width, decoded.height)
        val (width, height) = if (decoded.width >= decoded.height) {
            edge to scaledSide(decoded.height, edge, long)
        } else {
            scaledSide(decoded.width, edge, long) to edge
        }
        return try {
            var current: BufferedImage = decoded.image
            while (current.width / 2 >= width && current.height / 2 >= height) {
                current = draw(current, current.width / 2, current.height / 2)
            }
            // ⚠ Always drawn once into TYPE_INT_RGB, even at full size: that draw is the conversion to sRGB.
            val rgb: BufferedImage = draw(current, width, height)
            val argb = IntArray(width * height)
            rgb.getRGB(0, 0, width, height, argb, 0, width)
            FaceImage(width, height, argb)
        } catch (e: OutOfMemoryError) {
            null
        }
    }

    /** [source] scaled bilinear to [width] × [height], composited over white (a transparent pixel is white, not black). */
    private fun draw(source: BufferedImage, width: Int, height: Int): BufferedImage {
        val out = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val g = out.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g.drawImage(source, 0, 0, width, height, Color.WHITE, null)
        } finally {
            g.dispose()
        }
        return out
    }

    private fun scaledSide(side: Int, edge: Int, long: Int): Int =
        if (edge == long) side else ((side.toLong() * edge + long / 2) / long).toInt().coerceAtLeast(1)

    internal companion object {
        /**
         * How many times the target edge the subsampled read keeps on its long side. ⚠ At least 2, so
         * the filtered halvings after it still average; 4 so that an image up to 4× the target is
         * read whole and only its filtered halvings shrink it.
         */
        const val DECODED_TO_TARGET: Int = 4

        /**
         * The power-of-two source subsampling for a [width] × [height] image: the largest step whose
         * read keeps the long side at least [DECODED_TO_TARGET] × [faceDecodeEdge]; 1 reads it whole.
         */
        fun sourceSubsampling(width: Int, height: Int): Int {
            val long: Int = maxOf(width, height)
            val floor: Long = DECODED_TO_TARGET.toLong() * faceDecodeEdge(width, height)
            var step = 1
            while (long / (step * 2L) >= floor) step *= 2
            return step
        }
    }
}
