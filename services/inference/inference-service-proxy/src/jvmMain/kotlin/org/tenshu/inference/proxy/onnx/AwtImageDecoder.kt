package org.tenshu.inference.proxy.onnx

import org.tenshu.inference.proxy.vision.FaceImage
import org.tenshu.inference.proxy.vision.orient
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.awt.image.DirectColorModel
import java.awt.image.Raster
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream

/**
 * The desktop half of preprocessing (IN-3b) — the arithmetic that follows is [ImagePreprocessing].
 *
 * ⚠⚠ **The crop-or-squash decision belongs to the model's profile, not to this file.** A centre
 * crop is the more *honest*-looking option — squashing distorts every photo in the library — but
 * the criterion is what the model was trained on, and SigLIP's own processor squashes.
 * `models.md` §3.7.1 is two sessions of quality numbers measured before that was understood.
 *
 * ⚠ This resampler is not Android's, so the same photograph yields slightly different vectors on
 * the two platforms. Tolerable only because IN-D5 keeps embeddings device-local — see
 * [ImagePreprocessing.preprocessPixels].
 *
 * ⚠ `ImageIO` does not decode HEIC. [withFallback] adds the platform's own codecs behind it — on
 * Windows WIC, which reads HEIC with the Store's extensions (`photos-ai-windows.md` A4); without one an
 * iPhone-shot library on desktop reads as unreadable files rather than as an error.
 *
 * ⚠ The bytes are decrypted content: read from an in-memory stream, never a temporary file
 * (`ImageIO.read(InputStream)` caches to one by default).
 */
object AwtImageDecoder : ImageDecoder {

    override fun decode(bytes: ByteArray, size: Int, centreCrop: Boolean): IntArray? {
        val image = read(bytes) ?: return null
        return pixelsOf(image, size, centreCrop)
    }

    /**
     * This decoder, then [fallback] for whatever `ImageIO` cannot read. The fallback decodes at twice
     * [size] on the image's SHORT side, so a centre crop still has the pixels it scales from, and is
     * turned upright by the orientation the fallback REPORTS ([PlatformRaster.orientation]), as
     * [AwtFaceImageDecoder] turns it: WIC reports a TIFF's or a raw file's EXIF turn still to apply, and 1
     * for a HEIC it has already turned by its `irot` — never the bytes' own EXIF, which would turn that
     * HEIC twice.
     */
    fun withFallback(fallback: PlatformImageFallback): ImageDecoder = ImageDecoder { bytes, size, centreCrop ->
        decode(bytes, size, centreCrop) ?: run {
            val raster = runCatching { fallback.decode(bytes) { w, h -> fallbackEdge(w, h, size) } }.getOrNull()
                ?: return@run null
            val stored = FaceImage(raster.width, raster.height, raster.argb)
            val turn = raster.orientation?.takeIf { it in 2..8 }
            val upright = if (turn == null) stored else orient(stored, turn)
            pixelsOf(rgbImage(upright.width, upright.height, upright.argb), size, centreCrop)
        }
    }

    /** Opaque packed pixels as a `TYPE_INT_RGB`-layout image over the same array — no copy. */
    private fun rgbImage(width: Int, height: Int, argb: IntArray): BufferedImage {
        val model = DirectColorModel(24, 0xFF0000, 0x00FF00, 0x0000FF)
        val raster = Raster.createPackedRaster(DataBufferInt(argb, argb.size), width, height, width, model.masks, null)
        return BufferedImage(model, raster, false, null)
    }

    /** The long edge at which the short side is twice [size], never above the source's own. */
    internal fun fallbackEdge(width: Int, height: Int, size: Int): Int {
        val long = maxOf(width, height).toLong()
        val short = minOf(width, height).coerceAtLeast(1).toLong()
        return minOf(long, (long * 2 * size + short - 1) / short).toInt()
    }

    private fun read(bytes: ByteArray): BufferedImage? = runCatching {
        ImageIO.read(MemoryCacheImageInputStream(ByteArrayInputStream(bytes)))
    }.getOrNull()

    /** ⚠ Also the harness's entry point, so the measurement and production resize identically. */
    fun pixelsOf(image: BufferedImage, size: Int, centreCrop: Boolean): IntArray {
        val source = if (centreCrop) {
            val side = minOf(image.width, image.height)
            image.getSubimage((image.width - side) / 2, (image.height - side) / 2, side, side)
        } else {
            image
        }

        val scaled = BufferedImage(size, size, BufferedImage.TYPE_INT_RGB)
        scaled.createGraphics().apply {
            drawImage(source.getScaledInstance(size, size, BufferedImage.SCALE_SMOOTH), 0, 0, null)
            dispose()
        }

        val argb = IntArray(size * size)
        scaled.getRGB(0, 0, size, size, argb, 0, size)
        return argb
    }
}
