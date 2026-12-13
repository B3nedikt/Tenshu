package app.tenshu.windows

import app.tenshu.windows.HeicFixtures.HEIC
import org.junit.Assume.assumeTrue
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class WicImageDecoderTest {

    private val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

    @Test
    fun wicIsCallableOnEveryWindowsHost() {
        assumeTrue("needs Windows: WIC", isWindows)
        assertTrue(WicImageDecoder.isAvailable())
    }

    @Test
    fun offWindowsEveryAnswerIsNo() {
        assumeTrue("the off-Windows half", !isWindows)
        assertEquals(WicImageDecoder.Outcome.Failed, WicImageDecoder.decode(png(quadrants(8, 4), 8, 4)))
        assertNull(WicImageDecoder.decodeUprightBgra(png(quadrants(8, 4), 8, 4)))
        assertNull(WicImageDecoder.heifSupport())
    }

    @Test
    fun decodesAPngPixelForPixel() {
        assumeTrue("needs Windows: WIC", isWindows)
        val pixels = quadrants(8, 4)
        val image = decoded(png(pixels, 8, 4))
        assertEquals(8, image.width)
        assertEquals(4, image.height)
        assertEquals(pixels.toList(), image.argb.toList())
        assertEquals(null, image.orientation, "a PNG records no orientation")
    }

    @Test
    fun aTransparentPixelComesBackWhiteAndOpaque() {
        assumeTrue("needs Windows: WIC", isWindows)
        val image = decoded(png(intArrayOf(0x00000000, 0x80FF0000.toInt()), 2, 1, alpha = true))
        assertEquals(0xFFFFFFFF.toInt(), image.argb[0])
        assertEquals(0xFFFF7F7F.toInt(), image.argb[1], "half-transparent red over white")
    }

    @Test
    fun decodesAJpegAndReadsItsExifOrientation() {
        assumeTrue("needs Windows: WIC", isWindows)
        val plain = decoded(jpeg(quadrants(32, 16), 32, 16))
        assertEquals(32, plain.width)
        assertEquals(16, plain.height)
        assertEquals(null, plain.orientation)
        assertQuadrantsRoughly(plain)
        for (orientation in 1..8) {
            val tagged = decoded(withExifOrientation(jpeg(quadrants(32, 16), 32, 16), orientation))
            assertEquals(orientation, tagged.orientation, "EXIF orientation $orientation")
            assertEquals(32, tagged.width, "pixels stay in stored order — the caller turns them")
            assertQuadrantsRoughly(tagged)
        }
    }

    @Test
    fun scalesDownToTheBoundAndNeverUp() {
        assumeTrue("needs Windows: WIC", isWindows)
        val bytes = png(quadrants(400, 200), 400, 200)
        val scaled = decoded(WicImageDecoder.decode(bytes, maxLongEdge = 100))
        assertEquals(100, scaled.width)
        assertEquals(50, scaled.height)
        assertQuadrantsRoughly(scaled)
        assertEquals(400, decoded(WicImageDecoder.decode(bytes, maxLongEdge = 1000)).width)
        assertEquals(400, decoded(WicImageDecoder.decode(bytes)).width)
        val chosen = decoded(WicImageDecoder.decode(bytes) { w, h -> (w + h) / 6 })
        assertEquals(100, chosen.width, "the bound may be chosen from the source size")
    }

    @Test
    fun bytesNoInstalledCodecReadsAreNoCodec() {
        assumeTrue("needs Windows: WIC", isWindows)
        assertEquals(WicImageDecoder.Outcome.NoCodec, WicImageDecoder.decode("not an image at all".encodeToByteArray()))
        assertEquals(WicImageDecoder.Outcome.NoCodec, WicImageDecoder.decode(ByteArray(0)))
        assertNull(WicImageDecoder.decodeUprightBgra("not an image at all".encodeToByteArray()))
    }

    @Test
    fun aPngWithNoPixelDataIsNoImageRatherThanAThrow() {
        assumeTrue("needs Windows: WIC", isWindows)
        // ⚠ Only the signature and IHDR: WIC's PNG codec fills a *partly* truncated image rather than
        // failing it, so only a file with no image data at all is dependably refused. ⚠ WIC answers that
        // with the same HRESULT as an unknown format, so it reads as NoCodec, not Failed.
        val bytes = png(quadrants(64, 64), 64, 64)
        val outcome = WicImageDecoder.decode(bytes.copyOf(33))
        assertTrue(outcome !is WicImageDecoder.Outcome.Decoded, "no pixel data is no image: $outcome")
    }

    /**
     * The one shared factory, from many threads at once — and from threads that never initialised COM,
     * which run in the MTA the decoder keeps alive.
     */
    @Test
    fun decodesConcurrentlyThroughTheSharedFactory() {
        assumeTrue("needs Windows: WIC", isWindows)
        val pixels = quadrants(64, 32)
        val bytes = png(pixels, 64, 32)
        val pool = Executors.newFixedThreadPool(8)
        try {
            val results = pool.invokeAll(List(64) { Callable { decoded(bytes).argb.toList() } }, 60, TimeUnit.SECONDS)
            results.forEach { assertEquals(pixels.toList(), it.get()) }
        } finally {
            pool.shutdownNow()
        }
    }

    /**
     * The factory is created and decodes when the load runs on a fresh thread that never initialised COM
     * — the worker that creates it joins the MTA itself.
     */
    @Test
    fun loadsAndDecodesFromAThreadThatNeverInitialisedCom() {
        assumeTrue("needs Windows: WIC", isWindows)
        val pixels = quadrants(16, 8)
        val bytes = png(pixels, 16, 8)
        var result: Result<List<Int>>? = null
        val thread = Thread {
            result = runCatching { WicBindings.load().decodeArgb(bytes) { w, h -> maxOf(w, h) }.argb.toList() }
        }
        thread.start()
        thread.join(60_000)
        assertEquals(pixels.toList(), assertNotNull(result).getOrThrow())
    }

    /** The BGRA entry: WIC's orientation applied once, written as the bytes B, G, R, A. */
    @Test
    fun theBgraDecodeIsTurnedUprightByTheJpegsOrientation() {
        assumeTrue("needs Windows: WIC", isWindows)
        val png = WicImageDecoder.decodeUprightBgra(png(quadrants(8, 4), 8, 4))
        assertNotNull(png)
        assertEquals(8 to 4, png.width to png.height)
        assertEquals(listOf<Byte>(0, 0, -1, -1), png.bgra.take(4), "red, opaque, as B G R A")

        // EXIF 6: stored landscape, shown as a quarter turn clockwise — so portrait, top-left blue.
        val turned = assertNotNull(WicImageDecoder.decodeUprightBgra(withExifOrientation(jpeg(quadrants(32, 16), 32, 16), 6)))
        assertEquals(16 to 32, turned.width to turned.height)
        fun at(x: Int, y: Int): Int {
            val i = (y * turned.width + x) * 4
            return (0xFF shl 24) or ((turned.bgra[i + 2].toInt() and 0xFF) shl 16) or
                ((turned.bgra[i + 1].toInt() and 0xFF) shl 8) or (turned.bgra[i].toInt() and 0xFF)
        }
        assertDominant(at(4, 8), 0, "top-left was the stored bottom-left: blue")
        assertDominant(at(12, 8), 16, "top-right was the stored top-left: red")
        assertEquals(8, assertNotNull(WicImageDecoder.decodeUprightBgra(png(quadrants(32, 16), 32, 16), maxLongEdge = 8)).width)
    }

    /**
     * A real HEIC (16×16, [HeicFixtures]). Needs the Store's HEIF and HEVC extensions, so it self-skips
     * on a PC without them — [WicImageDecoder.heifSupport] says which.
     */
    @Test
    fun decodesARealHeicWhereTheExtensionsAreInstalled() {
        assumeTrue("needs WIC with the HEIF and HEVC extensions", WicImageDecoder.heifSupport() == WicImageDecoder.HeifSupport.OK)
        val image = decoded(WicImageDecoder.decode(HEIC))
        assertEquals(16, image.width)
        assertEquals(16, image.height)
        assertEquals(1, image.orientation)
        assertEquals(8, decoded(WicImageDecoder.decode(HEIC, maxLongEdge = 8)).width)
    }

    /**
     * The HEIF rule, measured on Windows 11 with HEIF Image Extensions 1.2: WIC **applies** the
     * container's own `irot` transform to the pixels and reports orientation 1, and ignores the EXIF
     * orientation inside the HEIF (informative there, per the HEIF spec). So a caller that also turned a
     * WIC-decoded HEIC by its EXIF tag would turn an iPhone photo twice.
     */
    @Test
    fun aHeicArrivesUprightFromItsIrotAndItsExifTagIsNotReapplied() {
        assumeTrue("needs WIC with the HEIF and HEVC extensions", WicImageDecoder.heifSupport() == WicImageDecoder.HeifSupport.OK)
        val upright = decoded(WicImageDecoder.decode(HEIC))
        val tagged = decoded(WicImageDecoder.decode(HeicFixtures.withExifOrientation(6)))
        assertEquals(1, tagged.orientation, "the EXIF tag is not an orientation still to apply")
        assertEquals(upright.argb.toList(), tagged.argb.toList())

        val turned = decoded(WicImageDecoder.decode(HeicFixtures.withIrot(1)))
        assertEquals(1, turned.orientation, "irot is already applied")
        // One anticlockwise quarter turn: the top row, left to right, becomes the left column, bottom to top.
        val topRow = (0 until 16).map { upright.argb[it] }
        val leftColumnUpwards = (15 downTo 0).map { turned.argb[it * 16] }
        assertEquals(topRow, leftColumnUpwards)
    }

    /**
     * The probe DECODES: a registered HEIF decoder is not enough, the HEVC payload needs its own
     * extension. Where WIC answers, the probe's answer agrees with a real decode.
     *
     * ⚠ Not every Windows host answers: on the public CI runner (Windows Server) WIC refuses to
     * create a HEIF decoder with an HRESULT other than "component not found", and the probe reports
     * that as "cannot ask" (null). There the test skips and names the HRESULT; anywhere else a null
     * still fails.
     */
    @Test
    fun theHeifProbeAgreesWithARealDecode() {
        assumeTrue("needs Windows: WIC", isWindows)
        val refused = runCatching { WicBindings.load().hasDecoderFor(WicImageDecoder.GUID_CONTAINER_FORMAT_HEIF) }
            .exceptionOrNull() as? WicException
        assumeTrue("WIC refused to create a HEIF decoder here: ${refused?.message}", refused == null)
        val support = assertNotNull(WicImageDecoder.heifSupport())
        val decodes = WicImageDecoder.decode(HEIC) is WicImageDecoder.Outcome.Decoded
        assertEquals(decodes, support == WicImageDecoder.HeifSupport.OK, "probe said $support")
        assertSame(support, WicImageDecoder.heifSupport(), "cached")
    }

    @Test
    fun theProbeImageIsAFreshCopyEachTime() {
        val first = HeifProbeSample.bytes()
        first[0] = 0x7F
        assertNotEquals(first.toList(), HeifProbeSample.bytes().toList())
        assertEquals("ftypheic", String(HeifProbeSample.bytes(), 4, 8, Charsets.ISO_8859_1))
    }

    // Stored, 2 wide × 3 tall:  1 2 / 3 4 / 5 6
    @Test
    fun everyOrientationLandsWhereTheExifTableSays() {
        val stored = intArrayOf(1, 2, 3, 4, 5, 6)
        val expected = mapOf(
            1 to Triple(2, 3, listOf(1, 2, 3, 4, 5, 6)),
            2 to Triple(2, 3, listOf(2, 1, 4, 3, 6, 5)), // mirrored
            3 to Triple(2, 3, listOf(6, 5, 4, 3, 2, 1)), // half turn
            4 to Triple(2, 3, listOf(5, 6, 3, 4, 1, 2)), // flipped
            5 to Triple(3, 2, listOf(1, 3, 5, 2, 4, 6)), // transposed
            6 to Triple(3, 2, listOf(5, 3, 1, 6, 4, 2)), // a quarter turn clockwise
            7 to Triple(3, 2, listOf(6, 4, 2, 5, 3, 1)), // transverse
            8 to Triple(3, 2, listOf(2, 4, 6, 1, 3, 5)), // a quarter turn anticlockwise
            0 to Triple(2, 3, listOf(1, 2, 3, 4, 5, 6)), // unknown: as stored
            9 to Triple(2, 3, listOf(1, 2, 3, 4, 5, 6)),
        )
        for ((orientation, want) in expected) {
            val out = IntArray(6)
            for (y in 0 until 3) for (x in 0 until 2) {
                out[WicImageDecoder.uprightIndex(x, y, 2, 3, orientation)] = stored[y * 2 + x]
            }
            assertEquals(want.third, out.toList(), "orientation $orientation")
        }
    }

    @Test
    fun theBoundKeepsTheAspectAndNeverUpscales() {
        assertEquals(100 to 50, WicBindings.bounded(400, 200, 100))
        assertEquals(50 to 100, WicBindings.bounded(200, 400, 100))
        assertEquals(400 to 200, WicBindings.bounded(400, 200, 0))
        assertEquals(400 to 200, WicBindings.bounded(400, 200, 4000))
        assertEquals(100 to 1, WicBindings.bounded(10000, 10, 100), "never a zero side")
    }

    @Test
    fun alphaFlattensOverWhite() {
        assertEquals(0xFF123456.toInt(), WicBindings.overWhite(0xFF123456.toInt()))
        assertEquals(0xFFFFFFFF.toInt(), WicBindings.overWhite(0x00123456))
        assertEquals(0xFF000000.toInt() or 0x7F7F7F, WicBindings.overWhite(0x80000000.toInt()))
    }

    /** The documented ids and slots, pinned: a wrong slot calls a different method on a real object. */
    @Test
    fun comIdsAndSlotsAreTheSdks() {
        assertEquals("317D06E8-5F24-433D-BDF7-79CE68D8ABC2", WicBindings.CLSID_WIC_IMAGING_FACTORY_2)
        assertEquals("EC5EC8A9-C395-4314-9C77-54D7A935FF70", WicBindings.IID_WIC_IMAGING_FACTORY)
        assertEquals("6FDDC324-4E03-4BFE-B185-3D77768DC90F", WicBindings.GUID_PIXEL_FORMAT_32BPP_BGRA)
        assertEquals("E1E62521-6787-405B-A339-500715B5763F", WicImageDecoder.GUID_CONTAINER_FORMAT_HEIF)
        assertEquals(0x88982F50.toInt(), WicImageDecoder.WINCODEC_ERR_COMPONENTNOTFOUND)
        assertEquals(0x88982F07.toInt(), WicImageDecoder.WINCODEC_ERR_UNKNOWNIMAGEFORMAT)
        assertEquals(2, WicBindings.SLOT_RELEASE)
        assertEquals(4, WicBindings.FACTORY_CREATE_DECODER_FROM_STREAM)
        assertEquals(7, WicBindings.FACTORY_CREATE_DECODER)
        assertEquals(10, WicBindings.FACTORY_CREATE_FORMAT_CONVERTER)
        assertEquals(11, WicBindings.FACTORY_CREATE_BITMAP_SCALER)
        assertEquals(14, WicBindings.FACTORY_CREATE_STREAM)
        assertEquals(16, WicBindings.STREAM_INITIALIZE_FROM_MEMORY)
        assertEquals(13, WicBindings.DECODER_GET_FRAME)
        assertEquals(3, WicBindings.SOURCE_GET_SIZE)
        assertEquals(7, WicBindings.SOURCE_COPY_PIXELS)
        assertEquals(8, WicBindings.FRAME_GET_METADATA_QUERY_READER)
        assertEquals(8, WicBindings.SCALER_INITIALIZE)
        assertEquals(8, WicBindings.CONVERTER_INITIALIZE)
        assertEquals(5, WicBindings.READER_GET_METADATA_BY_NAME)
    }

    private fun decoded(bytes: ByteArray): WicImageDecoder.Image = decoded(WicImageDecoder.decode(bytes))

    private fun decoded(outcome: WicImageDecoder.Outcome): WicImageDecoder.Image =
        assertIs<WicImageDecoder.Outcome.Decoded>(outcome, "expected a decode, got $outcome").image

    /** Red, green / blue, white quadrants. */
    private fun quadrants(width: Int, height: Int): IntArray = IntArray(width * height) { i ->
        val x = i % width
        val y = i / width
        when {
            y < height / 2 && x < width / 2 -> 0xFFFF0000.toInt()
            y < height / 2 -> 0xFF00FF00.toInt()
            x < width / 2 -> 0xFF0000FF.toInt()
            else -> 0xFFFFFFFF.toInt()
        }
    }

    private fun assertQuadrantsRoughly(image: WicImageDecoder.Image) {
        fun at(x: Int, y: Int) = image.argb[y * image.width + x]
        val w = image.width
        val h = image.height
        assertDominant(at(w / 4, h / 4), 16, "top-left is red")
        assertDominant(at(3 * w / 4, h / 4), 8, "top-right is green")
        assertDominant(at(w / 4, 3 * h / 4), 0, "bottom-left is blue")
    }

    private fun assertDominant(pixel: Int, shift: Int, message: String) {
        val channel = (pixel ushr shift) and 0xFF
        val others = listOf(16, 8, 0).filter { it != shift }.map { (pixel ushr it) and 0xFF }
        assertTrue(channel > 200 && others.all { it < 60 }, "$message: 0x%08X".format(pixel))
    }

    private fun png(pixels: IntArray, width: Int, height: Int, alpha: Boolean = false): ByteArray =
        encode(pixels, width, height, if (alpha) BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB, "png")

    private fun jpeg(pixels: IntArray, width: Int, height: Int): ByteArray =
        encode(pixels, width, height, BufferedImage.TYPE_INT_RGB, "jpg")

    private fun encode(pixels: IntArray, width: Int, height: Int, type: Int, format: String): ByteArray {
        val image = BufferedImage(width, height, type)
        image.setRGB(0, 0, width, height, pixels, 0, width)
        return ByteArrayOutputStream().also { assertTrue(ImageIO.write(image, format, it)) }.toByteArray()
    }

    /** [jpeg] with an EXIF APP1 segment holding only the orientation tag (0x0112), right after SOI. */
    private fun withExifOrientation(jpeg: ByteArray, orientation: Int): ByteArray {
        val tiff = byteArrayOf(
            'M'.code.toByte(), 'M'.code.toByte(), 0, 42, 0, 0, 0, 8, // big-endian header, IFD0 at 8
            0, 1, // one entry
            0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, orientation.toByte(), 0, 0, // Orientation, SHORT, 1
            0, 0, 0, 0, // no next IFD
        )
        val payload = "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1) + tiff
        val length = payload.size + 2
        val app1 = byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (length shr 8).toByte(), length.toByte()) + payload
        return jpeg.copyOfRange(0, 2) + app1 + jpeg.copyOfRange(2, jpeg.size)
    }
}
