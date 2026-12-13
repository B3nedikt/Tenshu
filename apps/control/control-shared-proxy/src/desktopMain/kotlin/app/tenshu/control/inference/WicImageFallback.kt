package app.tenshu.control.inference

import app.tenshu.windows.WicImageDecoder
import org.tenshu.inference.proxy.onnx.PlatformImageFallback
import org.tenshu.inference.proxy.onnx.PlatformRaster

/**
 * The inference decoders' fallback for bytes `javax.imageio` cannot read: Windows' own codecs through
 * WIC, so a HEIC is indexed for People, pets and search wherever the Store's HEIF/HEVC extensions are
 * installed (`photos-ai-windows.md` A4). Off Windows, or without the extensions, every answer is `null`
 * — the decode it backs then reads the file as "not an image", as before.
 *
 * ⚠ The orientation is WIC's own ([WicImageDecoder.Image.orientation]): a HEIC arrives already turned by
 * its `irot`, so its EXIF tag must not be applied again.
 */
object WicImageFallback : PlatformImageFallback {
    override fun decode(bytes: ByteArray, longEdgeFor: (width: Int, height: Int) -> Int): PlatformRaster? {
        val decoded = WicImageDecoder.decode(bytes, longEdgeFor) as? WicImageDecoder.Outcome.Decoded ?: return null
        val image = decoded.image
        return PlatformRaster(image.width, image.height, image.argb, image.orientation)
    }
}
