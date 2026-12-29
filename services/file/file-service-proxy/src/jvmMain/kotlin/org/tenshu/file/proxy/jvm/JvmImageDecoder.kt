package org.tenshu.file.proxy.jvm

import app.tenshu.macos.MacImageDecoder
import app.tenshu.windows.WicImageDecoder
import org.tenshu.core.file.isCameraRawName
import org.tenshu.core.file.readMediaMetadata
import org.tenshu.file.proxy.ExifUpright
import java.awt.RenderingHints
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.awt.image.DirectColorModel
import java.awt.image.Raster
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO

/**
 * The JVM's image decode — the one expensive step both thumbnail paths share, behind one seam so a
 * test can count it (`media-processing-pipeline-sweep.md` P1a: *"1 decode per upload"*).
 *
 * [decode] is the whole image at full size — what [JvmGetPreviewImplementation] has always done, and
 * what [JvmThumbnailLadderRenderer] now does once per upload instead of once per rung.
 *
 * ⚠⚠ No subsampled read here: `setSourceSubsampling` picks pixels without filtering them and turned
 * 1 px stripes into a solid black rung (see [JvmThumbnailLadderRenderer]).
 */
internal interface JvmImageDecoder {

    /**
     * The whole image at full size, or `null` when nothing here can read it. [fileName] is the file's
     * name, by which a camera raw ([isCameraRawName]) skips `javax.imageio`; `""` when unknown.
     */
    fun decode(bytes: ByteArray, fileName: String = ""): BufferedImage?

    /**
     * Whether this machine has a codec for camera raw at all, so a raw is worth reading in full to decode.
     * ⚠ May block on its first call (WIC's probe), then answers from cache.
     */
    fun decodesCameraRaw(): Boolean = true

    object Default : JvmImageDecoder {

        /** macOS's ImageIO bridge, or WIC with the *Raw Image Extension*; Linux has neither. */
        override fun decodesCameraRaw(): Boolean =
            MacImageDecoder.isAvailable() || WicImageDecoder.rawSupport() == WicImageDecoder.RawSupport.OK

        /**
         * Decode [bytes] to a `BufferedImage`, falling back to macOS's ImageIO for
         * anything `javax.imageio` can't read.
         *
         * `ImageIO.read` has no HEIF plugin, so a HEIC — the iOS camera default —
         * returned `null` here and the file got **no thumbnail at all** on any device
         * (uploads from an iPhone were unaffected: `IosGetPreviewImplementation`
         * transcodes its preview to JPEG/PNG before it syncs, so only a HEIC uploaded
         * *from a Mac* hit this). [MacImageDecoder] shells out to the platform's own
         * codecs and hands back PNG/JPEG, which `ImageIO` then reads happily — the
         * same bridge the Compose viewer uses, hence the shared Compose-free module
         * (`drive-content-preview.md` §3.1).
         *
         * Keyed on `ImageIO` *failing* rather than on a format list, so exotic TIFFs,
         * camera raw and (on recent macOS) AVIF come along for free; JPEG and PNG
         * succeed on the first line and never spawn a process. Off macOS the fallback
         * is a no-op and the answer stays `null`, exactly as before.
         *
         * On Windows the same position is held by [WicImageDecoder] — the Windows Imaging Component,
         * which reads HEIC through the Store's HEIF/HEVC extensions, plus camera raw and WebP
         * (`drive-content-preview.md` §3.1). Without the extensions a HEIC still answers `null`.
         *
         * ⚠⚠ **A camera raw never reaches `javax.imageio`.** Most raws are TIFFs whose IFD 0 is the
         * camera's small thumbnail (160 × 120 in a NEF, 256 px in a DNG), and `ImageIO`'s TIFF reader
         * reads that as the photograph — every rung minted from it would be a blurred stamp, synced to
         * every peer. So a raw goes to the platform codec alone: macOS's, or WIC's raw decoder (the *Raw
         * Image Extension*; never WIC's sniff, whose TIFF and DNG decoders read the same stamp), bounded at
         * [RAW_DECODE_CEILING]. Where neither reads it, it answers `null`.
         */
        override fun decode(bytes: ByteArray, fileName: String): BufferedImage? {
            if (isCameraRawName(fileName)) {
                MacImageDecoder.decode(bytes)?.let { transcoded -> return readImageIo(transcoded) }
                return wicImage(WicImageDecoder.decodeCameraRaw(bytes, maxLongEdge = RAW_DECODE_CEILING))
            }
            // ⚠⚠ Upright (`ExifUpright`): `ImageIO` ignores EXIF, so a portrait JPEG decoded here
            // lay on its side in every rung minted from it. The ImageIO-bridge answer is NOT turned:
            // macOS applies the orientation itself, and turning it again is the double rotation.
            readImageIo(bytes)?.let { return it.upright(readMediaMetadata(bytes).orientation) }
            MacImageDecoder.decode(bytes)?.let { transcoded -> return readImageIo(transcoded) }
            return wicImage(WicImageDecoder.decode(bytes, maxLongEdge = WIC_DECODE_CEILING))
        }

        /**
         * ⚠⚠ Turned by the orientation WIC reports, never by [readMediaMetadata]'s: for a HEIC, WIC has
         * already applied the container's `irot` and answers 1, while the EXIF inside an iPhone HEIC
         * still says 6 — turning by that is the double rotation ([WicImageDecoder.Image.orientation]).
         * For a raw WIC reports the EXIF turn and applies none, so this turns it.
         */
        private fun wicImage(decoded: WicImageDecoder.Outcome): BufferedImage? {
            val image = (decoded as? WicImageDecoder.Outcome.Decoded)?.image ?: return null
            return try {
                opaqueRgbImage(image.width, image.height, image.argb).upright(image.orientation)
            } catch (e: OutOfMemoryError) {
                null
            }
        }

        /**
         * The longest edge the WIC fallback decodes at. ⚠ A memory bound, not a quality target:
         * every rung and viewer render is well under it, and a 100 MP raw read whole would be 400 MB.
         */
        private const val WIC_DECODE_CEILING = 8192

        /**
         * The longest edge a camera raw is decoded at: the largest anything asks of one — the viewer's
         * hero, `HeroPreviewSize.MAX_HERO_PX`, and the top rung at twice its 2048 px. ⚠ Tighter than
         * [WIC_DECODE_CEILING] because a raw is routinely 45–60 MP: at 8192 px a 50 MP raw would be read
         * whole, 200 MB of pixels on this heap. Most raws carry a full-size JPEG preview, which WIC reads
         * instead of developing the sensor data whenever it covers this bound (`WicImageDecoder`).
         */
        internal const val RAW_DECODE_CEILING = 4096

        /**
         * Turned by one `drawImage` through an [AffineTransform] — native loops, one allocation,
         * and the same colour handling as [JvmThumbnailRaster.scale] (a per-pixel `getRGB` copy
         * would brighten a linear-grey JPEG). Exact quarter turns, so nearest neighbour is lossless.
         */
        private fun BufferedImage.upright(orientation: Int?): BufferedImage {
            val turn = ExifUpright.turnFor(orientation) ?: return this
            val w = width.toDouble()
            val h = height.toDouble()
            // `concatenate` applies its argument FIRST: the mirror, then the turn.
            val transform = when (turn.clockwiseDegrees) {
                90 -> AffineTransform(0.0, 1.0, -1.0, 0.0, h, 0.0) // (x, y) -> (h - y, x)
                180 -> AffineTransform(-1.0, 0.0, 0.0, -1.0, w, h) // (x, y) -> (w - x, h - y)
                270 -> AffineTransform(0.0, -1.0, 1.0, 0.0, 0.0, w) // (x, y) -> (y, w - x)
                else -> AffineTransform()
            }
            if (turn.mirror) transform.concatenate(AffineTransform(-1.0, 0.0, 0.0, 1.0, w, 0.0))
            val swaps = turn.clockwiseDegrees % 180 != 0
            val outWidth = if (swaps) height else width
            val outHeight = if (swaps) width else height
            // ⚠ RGB unless the source has alpha: a rung under its edge cap is encoded straight from
            // this image, and ImageIO's JPEG writer refuses an ARGB one.
            val type = if (colorModel.hasAlpha()) BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB
            val turned = BufferedImage(outWidth, outHeight, type)
            val g = turned.createGraphics()
            try {
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR)
                g.drawImage(this, transform, null)
            } finally {
                g.dispose()
            }
            return turned
        }

        private fun readImageIo(bytes: ByteArray): BufferedImage? = try {
            // ⚠ In memory: `ImageIO.read(InputStream)` caches to a temporary FILE by default, and these
            // are decrypted bytes.
            ImageIO.read(javax.imageio.stream.MemoryCacheImageInputStream(ByteArrayInputStream(bytes)))
        } catch (e: Exception) {
            // A malformed payload can throw out of the reader rather than returning
            // null; treat both as "ImageIO can't read this" so the ImageIO-bridge
            // fallback still gets its turn.
            null
        }
    }
}

/**
 * Opaque packed pixels as a `TYPE_INT_RGB` image over the same array — no second copy. Shared by the
 * WIC fallback and the Media Foundation poster ([JvmVideoPosterExtractor]).
 */
internal fun opaqueRgbImage(width: Int, height: Int, argb: IntArray): BufferedImage {
    val model = DirectColorModel(24, 0xFF0000, 0x00FF00, 0x0000FF)
    val raster = Raster.createPackedRaster(
        DataBufferInt(argb, argb.size), width, height, width, model.masks, null,
    )
    return BufferedImage(model, raster, false, null)
}