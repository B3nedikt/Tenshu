package org.tenshu.inference.proxy.onnx

/**
 * The platform's own image codecs, for bytes `javax.imageio` cannot read — a HEIC above all, which
 * Windows reads through WIC with the Store's HEIF/HEVC extensions (`photos-ai-windows.md` A4).
 *
 * ⚠ Injected, never reached from here: this module takes no dependency on `:windows-helpers`. Control's
 * desktop proxy module supplies the implementation ([AwtFaceImageDecoder], [AwtImageDecoder.withFallback]).
 *
 * ⚠ In memory only, like every decode here: the bytes are decrypted content.
 */
fun interface PlatformImageFallback {
    /**
     * [bytes] decoded with its long edge at most `longEdgeFor(width, height)` of the source's own size,
     * never enlarged; `null` when nothing on this machine reads them.
     */
    fun decode(bytes: ByteArray, longEdgeFor: (width: Int, height: Int) -> Int): PlatformRaster?
}

/**
 * A [PlatformImageFallback] decode: `width × height` packed opaque ARGB, row-major. [orientation] is the
 * EXIF orientation 1–8 still to apply to these pixels (`null` for none) — ⚠ the decoder's answer, not the
 * bytes' tag: WIC applies a HEIC's own `irot` and answers 1 while the EXIF inside it still says 6.
 */
class PlatformRaster(val width: Int, val height: Int, val argb: IntArray, val orientation: Int?) {
    init {
        require(width > 0 && height > 0 && argb.size == width * height) { "${argb.size} pixels is not a ${width}x$height image" }
    }
}
