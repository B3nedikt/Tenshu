package org.tenshu.inference.proxy.onnx

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * [AwtImageDecoder.withFallback]: the search embedding's decode hands what `ImageIO` cannot read (a HEIC)
 * to the platform's codecs — WIC on Windows (`photos-ai-windows.md` A4) — and resizes it exactly as an
 * `ImageIO` image.
 */
class AwtImageDecoderFallbackTest {

    @Test
    fun whatImageIoCannotReadIsDecodedByTheFallbackAndResizedTheSameWay() {
        val red = IntArray(40 * 20) { 0xFFFF0000.toInt() }
        var asked: Int? = null
        val decoder = AwtImageDecoder.withFallback { _, longEdgeFor ->
            asked = longEdgeFor(4000, 2000)
            PlatformRaster(40, 20, red, orientation = 1)
        }
        val pixels = assertNotNull(decoder.decode(HEIC_LIKE, size = 8, centreCrop = true))
        assertEquals(64, pixels.size)
        assertEquals(0xFFFF0000.toInt(), pixels[27] or 0xFF000000.toInt())
        assertEquals(32, asked, "twice the size on the short side: 16 px of 2000 is 32 of 4000")
    }

    /**
     * The fallback's own orientation is applied — WIC reports a TIFF's or a raw file's EXIF turn still to
     * apply — exactly as [AwtFaceImageDecoder] applies it. EXIF 6 is a quarter turn clockwise: a stored
     * landscape whose left half is red and right half blue comes out portrait, red on top.
     */
    @Test
    fun theFallbacksOrientationIsApplied() {
        val red = 0xFFFF0000.toInt()
        val blue = 0xFF0000FF.toInt()
        val stored = IntArray(40 * 20) { i -> if (i % 40 < 20) red else blue }
        val turned = AwtImageDecoder.withFallback { _, _ -> PlatformRaster(40, 20, stored, orientation = 6) }
        val pixels = assertNotNull(turned.decode(HEIC_LIKE, size = 8, centreCrop = false))
        assertEquals(64, pixels.size)
        assertEquals(red, pixels[1 * 8 + 4] or 0xFF000000.toInt(), "the top is the stored left: red")
        assertEquals(blue, pixels[6 * 8 + 4] or 0xFF000000.toInt(), "the bottom is the stored right: blue")

        val upright = AwtImageDecoder.withFallback { _, _ -> PlatformRaster(40, 20, stored, orientation = 1) }
        val asStored = assertNotNull(upright.decode(HEIC_LIKE, size = 8, centreCrop = false))
        assertEquals(red, asStored[4 * 8 + 1] or 0xFF000000.toInt(), "orientation 1 is left as stored")
        assertEquals(blue, asStored[4 * 8 + 6] or 0xFF000000.toInt())
    }

    @Test
    fun readableBytesNeverReachTheFallback() {
        val decoder = AwtImageDecoder.withFallback { _, _ -> error("not for a PNG") }
        assertNotNull(decoder.decode(png(), size = 4, centreCrop = false))
        assertNull(AwtImageDecoder.withFallback { _, _ -> null }.decode(HEIC_LIKE, 4, false))
        assertNull(AwtImageDecoder.withFallback { _, _ -> error("broken codec") }.decode(HEIC_LIKE, 4, false))
    }

    @Test
    fun theFallbackEdgeNeverExceedsTheSource() {
        assertEquals(800, AwtImageDecoder.fallbackEdge(4000, 2000, 200))
        assertEquals(800, AwtImageDecoder.fallbackEdge(2000, 4000, 200))
        assertEquals(300, AwtImageDecoder.fallbackEdge(300, 200, 384), "a small source is read whole")
    }

    private fun png(): ByteArray {
        val image = BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB)
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }
}
