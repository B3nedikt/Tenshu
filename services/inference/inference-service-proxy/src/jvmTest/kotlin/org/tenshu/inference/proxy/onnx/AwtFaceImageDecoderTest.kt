package org.tenshu.inference.proxy.onnx

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import org.tenshu.inference.proxy.vision.FACE_DECODE_MAX_EDGE
import org.tenshu.inference.proxy.vision.FaceImage
import org.tenshu.inference.proxy.vision.orient
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Windows/Linux upright decode (`photos-ai-windows.md` A1): every EXIF orientation comes out
 * upright, a caller-named orientation wins over the bytes', the long edge is bounded the way
 * Android's power-of-two rule bounds it, the downscale is filtered, and non-image bytes are `null`.
 *
 * The picture is four flat quadrants (`JvmUprightRenderTest`'s fixture), so a turn of any kind moves
 * a known colour to a known corner.
 */
class AwtFaceImageDecoderTest {

    @Test
    fun everyOrientationComesOutUpright() {
        for (orientation in 1..8) {
            val decoder = AwtFaceImageDecoder(orientationOf = { orientation })
            val image = assertNotNull(decoder.decodeUpright(cameraPng(orientation), orientation = null), "orientation $orientation")
            assertEquals(WIDTH to HEIGHT, image.width to image.height, "orientation $orientation: shown size")
            assertQuadrants(image, "orientation $orientation")
        }
    }

    @Test
    fun aNamedOrientationIsAppliedInsteadOfTheBytesOwn() {
        // The bytes say 6; the caller says the stored pixels are already upright.
        val upright = AwtFaceImageDecoder(orientationOf = { 6 }).decodeUpright(png(uprightPixels(), WIDTH, HEIGHT), orientation = 1)
        assertQuadrants(assertNotNull(upright), "named 1 over a tagged 6")
        // And a named turn is applied over the stored pixels whatever the bytes say.
        val turned = AwtFaceImageDecoder(orientationOf = { 1 }).decodeUpright(cameraPng(8), orientation = 8)
        assertQuadrants(assertNotNull(turned), "named 8 over a tagged 1")
        assertNull(AwtFaceImageDecoder(orientationOf = { 1 }).decodeUpright(cameraPng(1), orientation = 9), "9 is no orientation")
    }

    @Test
    fun anUnreadableOrientationIsUpright() {
        val bytes = png(uprightPixels(), WIDTH, HEIGHT)
        assertQuadrants(assertNotNull(AwtFaceImageDecoder(orientationOf = { error("no EXIF reader") }).decodeUpright(bytes, null)), "throws")
        assertQuadrants(assertNotNull(AwtFaceImageDecoder(orientationOf = { null }).decodeUpright(bytes, null)), "null")
        assertQuadrants(assertNotNull(AwtFaceImageDecoder(orientationOf = { 42 }).decodeUpright(bytes, null)), "out of range")
    }

    @Test
    fun theLongEdgeIsHalvedUntilItIsWithinTheBound() {
        // Long and thin, so the halving path runs past FACE_DECODE_MAX_EDGE at a few kB of pixels.
        val w = 5000
        val h = 40
        val pixels = IntArray(w * h) { i -> quadrantColour(i % w, i / w, w, h) }
        val image = assertNotNull(AwtFaceImageDecoder(orientationOf = { 6 }).decodeUpright(png(pixels, w, h), null))
        // 5000 → 2500 → 1250 (Android's inSampleSize 4), then turned: 10 × 1250.
        assertEquals(10 to 1250, image.width to image.height)
        assertTrue(maxOf(image.width, image.height) <= FACE_DECODE_MAX_EDGE)
        // Turned 6 (90° clockwise): the stored left half (red over blue) is now the top half.
        assertEquals(BLUE, nearest(image.argb[(image.height / 4) * image.width + image.width / 4]))
        assertEquals(RED, nearest(image.argb[(image.height / 4) * image.width + 3 * image.width / 4]))
    }

    /**
     * ⚠⚠ A huge image is read subsampled (a full-size decode of 50 MP can exhaust the heap), but never
     * below [AwtFaceImageDecoder.DECODED_TO_TARGET] × the target edge, so the filtered halvings still
     * do the shrinking.
     */
    @Test
    fun aHugeImageIsReadSubsampledButNeverBelowTheFilteredFloor() {
        assertEquals(1, AwtFaceImageDecoder.sourceSubsampling(64, 32))
        assertEquals(1, AwtFaceImageDecoder.sourceSubsampling(4 * FACE_DECODE_MAX_EDGE, 8), "4× the target is read whole")
        assertEquals(1, AwtFaceImageDecoder.sourceSubsampling(5000, 3000))
        // 8660 × 5773 (50 MP): target 1082, read at 4330.
        assertEquals(2, AwtFaceImageDecoder.sourceSubsampling(8660, 5773))
        // 20000: target 1250, read at 5000.
        assertEquals(4, AwtFaceImageDecoder.sourceSubsampling(20000, 12))
        assertEquals(4, AwtFaceImageDecoder.sourceSubsampling(12, 20000), "portrait alike")
        for (long in listOf(100, 2049, 4097, 8193, 16385, 40000, 100_000)) {
            val step = AwtFaceImageDecoder.sourceSubsampling(long, 1)
            val target = org.tenshu.inference.proxy.vision.faceDecodeEdge(long, 1)
            assertTrue(step == 1 || long / step >= AwtFaceImageDecoder.DECODED_TO_TARGET * target, "$long read at ${long / step}, target $target")
        }

        // End to end: 20000 × 16 read at 5000 × 4, halved to 2500, drawn to 1250 × 1, left half red.
        val w = 20000
        val h = 16
        val pixels = IntArray(w * h) { i -> if (i % w < w / 2) RED else GREEN }
        val image = assertNotNull(AwtFaceImageDecoder(orientationOf = { null }).decodeUpright(png(pixels, w, h), null))
        assertEquals(1250 to 1, image.width to image.height)
        assertEquals(RED, nearest(image.argb[image.width / 4]))
        assertEquals(GREEN, nearest(image.argb[3 * image.width / 4]))
    }

    /** A transparent pixel is drawn over white — never the black an RGB raster starts as. */
    @Test
    fun transparencyIsDrawnOverWhite() {
        val w = 32
        val h = 16
        val image = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        // Left half fully transparent, right half opaque blue.
        image.setRGB(0, 0, w, h, IntArray(w * h) { i -> if (i % w < w / 2) 0x00000000 else BLUE }, 0, w)
        val bytes = ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
        val decoded = assertNotNull(AwtFaceImageDecoder(orientationOf = { null }).decodeUpright(bytes, null))
        assertEquals(WHITE, decoded.argb[(h / 2) * w + w / 4], "a transparent pixel")
        assertEquals(BLUE, nearest(decoded.argb[(h / 2) * w + 3 * w / 4]))
        assertTrue(decoded.argb.all { it ushr 24 == 0xFF })
    }

    /** ⚠⚠ Filtered, not picked: 1 px black/white stripes halved are grey, never one of the two. */
    @Test
    fun theDownscaleAveragesRatherThanPicks() {
        val w = 4 * FACE_DECODE_MAX_EDGE
        val h = 8
        val stripes = IntArray(w * h) { i -> if ((i % w) % 2 == 0) BLACK else WHITE }
        val image = assertNotNull(AwtFaceImageDecoder(orientationOf = { null }).decodeUpright(png(stripes, w, h), null))
        assertEquals(FACE_DECODE_MAX_EDGE, image.width)
        val grey = image.argb[image.width / 2] and 0xFF
        assertTrue(grey in 96..160, "a stripe average, got $grey")
    }

    @Test
    fun bytesThatAreNotAnImageAreNull() {
        val decoder = AwtFaceImageDecoder(orientationOf = { 1 })
        assertNull(decoder.decodeUpright("not an image".encodeToByteArray(), null))
        assertNull(decoder.decodeUpright(ByteArray(0), null))
        assertNull(decoder.decodeUpright(png(uprightPixels(), WIDTH, HEIGHT).copyOf(40), null))
    }

    /**
     * What `ImageIO` cannot read goes to the platform fallback (WIC on Windows, `photos-ai-windows.md` A4),
     * bounded by the face edge and turned by the fallback's OWN orientation — never by the bytes' EXIF,
     * which for a HEIC WIC has already applied through the container's `irot`.
     */
    @Test
    fun unreadableBytesGoToTheFallbackTurnedByItsOrientationNotTheBytes() {
        val bounds = mutableListOf<Int>()
        val stored = orient(FaceImage(WIDTH, HEIGHT, uprightPixels()), 8)
        val fallback = PlatformImageFallback { _, longEdgeFor ->
            bounds += longEdgeFor(5000, 3000)
            PlatformRaster(stored.width, stored.height, stored.argb, orientation = 6)
        }
        val decoder = AwtFaceImageDecoder(orientationOf = { 3 }, fallback = fallback)
        val image = assertNotNull(decoder.decodeUpright(HEIC_LIKE, orientation = null))
        assertEquals(WIDTH to HEIGHT, image.width to image.height)
        assertQuadrants(image, "turned by the fallback's 6, not the bytes' 3")
        assertEquals(listOf(org.tenshu.inference.proxy.vision.faceDecodeEdge(5000, 3000)), bounds)

        val upright = PlatformImageFallback { _, _ -> PlatformRaster(WIDTH, HEIGHT, uprightPixels(), orientation = 1) }
        assertQuadrants(assertNotNull(AwtFaceImageDecoder({ 6 }, upright).decodeUpright(HEIC_LIKE, null)), "WIC's 1 over a tagged 6")
    }

    @Test
    fun readableBytesNeverReachTheFallbackAndAFailingOneIsNull() {
        val decoder = AwtFaceImageDecoder(orientationOf = { null }, fallback = { _, _ -> error("not for a PNG") })
        assertQuadrants(assertNotNull(decoder.decodeUpright(png(uprightPixels(), WIDTH, HEIGHT), null)), "png")
        assertNull(decoder.decodeUpright(HEIC_LIKE, null), "a throwing fallback is no image")
        assertNull(AwtFaceImageDecoder({ null }, { _, _ -> null }).decodeUpright(HEIC_LIKE, null))
    }

    @Test
    fun theOutputIsOpaque() {
        val image = assertNotNull(AwtFaceImageDecoder(orientationOf = { null }).decodeUpright(png(uprightPixels(), WIDTH, HEIGHT), null))
        assertTrue(image.argb.all { it ushr 24 == 0xFF })
    }

    /**
     * The PNG a camera would store for [orientation]: the upright picture laid out the way that tag
     * describes. Built by [orient] with the inverse turn (6 and 8 undo each other; the rest undo
     * themselves) — `orient` itself is pinned by its own tests.
     */
    private fun cameraPng(orientation: Int): ByteArray {
        val inverse = when (orientation) {
            6 -> 8
            8 -> 6
            else -> orientation
        }
        val stored = orient(FaceImage(WIDTH, HEIGHT, uprightPixels()), inverse)
        return png(stored.argb, stored.width, stored.height)
    }

    private fun uprightPixels(): IntArray = IntArray(WIDTH * HEIGHT) { i -> quadrantColour(i % WIDTH, i / WIDTH, WIDTH, HEIGHT) }

    private fun png(argb: IntArray, width: Int, height: Int): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        image.setRGB(0, 0, width, height, argb, 0, width)
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }

    private fun assertQuadrants(image: FaceImage, what: String) {
        val w = image.width
        val h = image.height
        for ((x, y) in listOf(w / 4 to h / 4, 3 * w / 4 to h / 4, w / 4 to 3 * h / 4, 3 * w / 4 to 3 * h / 4)) {
            assertEquals(nearest(quadrantColour(x, y, w, h)), nearest(image.argb[y * w + x]), "$what at ($x, $y)")
        }
    }

    private fun quadrantColour(x: Int, y: Int, w: Int, h: Int): Int = when {
        y < h / 2 && x < w / 2 -> RED
        y < h / 2 -> GREEN
        x < w / 2 -> BLUE
        else -> WHITE
    }

    private fun nearest(argb: Int): Int = listOf(RED, GREEN, BLUE, WHITE).minBy { c ->
        listOf(16, 8, 0).sumOf { shift -> abs(((argb shr shift) and 0xFF) - ((c shr shift) and 0xFF)) }
    }

    private companion object {
        const val WIDTH = 64
        const val HEIGHT = 32
        const val RED = 0xFFFF0000.toInt()
        const val GREEN = 0xFF00FF00.toInt()
        const val BLUE = 0xFF0000FF.toInt()
        const val WHITE = 0xFFFFFFFF.toInt()
        const val BLACK = 0xFF000000.toInt()
    }
}
