package app.tenshu.windows

import org.junit.Assume.assumeTrue
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Camera raw through WIC (`desktop-windows-port.md` §3.13): Windows' raw decoder, which is the Store's *Raw
 * Image Extension*. Every raw here is a DNG written by [RawProbeSample] — flat colours, never a photograph.
 *
 * The decoding tests self-skip on a PC without the extension ([WicImageDecoder.rawSupport] says so); the
 * header tests run everywhere.
 */
class WicRawDecodeTest {

    private val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

    private fun assumeRaw() {
        assumeTrue("needs WIC with the Raw Image Extension", WicImageDecoder.rawSupport() == WicImageDecoder.RawSupport.OK)
    }

    @Test
    fun aDngDecodesThroughTheRawExtension() {
        assumeRaw()
        val image = decoded(WicImageDecoder.decode(RawFixtures.quadrants()))
        assertEquals(64 to 32, image.width to image.height)
        assertEquals(1, image.orientation)
        assertQuadrants(image.width, image.height) { x, y -> image.argb[y * image.width + x] }
    }

    /**
     * A raw's EXIF turn is REPORTED and not applied — unlike a HEIC's `irot` — so the caller turns it, and
     * [WicImageDecoder.decodeUprightBgra] does.
     */
    @Test
    fun aRawReportsItsOrientationAndTheBgraEntryTurnsIt() {
        assumeRaw()
        val stored = decoded(WicImageDecoder.decode(RawFixtures.quadrants(orientation = 6)))
        assertEquals(6, stored.orientation)
        assertEquals(64 to 32, stored.width to stored.height, "stored order: the caller turns it")

        val upright = assertNotNull(WicImageDecoder.decodeUprightBgra(RawFixtures.quadrants(orientation = 6)))
        assertEquals(32 to 64, upright.width to upright.height)
        // A quarter turn clockwise: the stored bottom-left (blue) is now the top-left.
        val i = (16 * upright.width + 8) * 4
        assertDominant(
            (0xFF shl 24) or ((upright.bgra[i + 2].toInt() and 0xFF) shl 16) or
                ((upright.bgra[i + 1].toInt() and 0xFF) shl 8) or (upright.bgra[i].toInt() and 0xFF),
            0, "top-left is the stored bottom-left: blue",
        )
    }

    /** The camera's own full-size JPEG is read instead of developing the raw, whenever it covers the bound. */
    @Test
    fun theEmbeddedPreviewIsReadWhenItCoversTheBound() {
        assumeRaw()
        val dng = RawFixtures.withPreview(400, 300, RED, 400, 300, BLUE)
        val thumbnail = decoded(WicImageDecoder.decode(dng, maxLongEdge = 100))
        assertEquals(100 to 75, thumbnail.width to thumbnail.height)
        assertDominant(thumbnail.argb[37 * 100 + 50], 0, "the preview, not the developed raw")
        assertDominant(decoded(WicImageDecoder.decode(dng)).argb[0], 0, "a full-size preview covers a full-size ask")
    }

    @Test
    fun aPreviewSmallerThanTheBoundIsNotUsed() {
        assumeRaw()
        val dng = RawFixtures.withPreview(400, 300, RED, 160, 120, BLUE)
        val developed = decoded(WicImageDecoder.decode(dng, maxLongEdge = 200))
        assertEquals(200 to 150, developed.width to developed.height)
        assertDominant(developed.argb[75 * 200 + 100], 16, "developed from the raw: red")
        assertDominant(decoded(WicImageDecoder.decode(dng, maxLongEdge = 100)).argb[0], 0, "covered: the preview")
    }

    /** A preview turned or cropped to another shape would come out turned wrong or squeezed. */
    @Test
    fun aPreviewOfAnotherShapeIsNotUsed() {
        assumeRaw()
        val dng = RawFixtures.withPreview(400, 300, RED, 300, 400, BLUE)
        val image = decoded(WicImageDecoder.decode(dng, maxLongEdge = 100))
        assertEquals(100 to 75, image.width to image.height)
        assertDominant(image.argb[37 * 100 + 50], 16, "the raw: red")
    }

    /**
     * ⚠⚠ The in-box DNG decoder reads only IFD 0 — here a 160 × 120 preview — and WIC's sniff would choose
     * it. The raw decoder is asked first, so the DNG comes back at its own size.
     */
    @Test
    fun aDngIsNotLeftToTheInBoxDecoder() {
        assumeRaw()
        val image = decoded(WicImageDecoder.decode(RawFixtures.withPreview(400, 300, RED, 160, 120, BLUE)))
        assertEquals(400 to 300, image.width to image.height)
        assertDominant(image.argb[150 * 400 + 200], 16, "developed from the raw: red")
    }

    @Test
    fun theRawProbeAgreesWithADecodeAndIsCached() {
        assumeTrue("needs Windows: WIC", isWindows)
        // `null` is the probe's third answer (WIC itself erred), and it has nothing to agree with.
        val support = WicImageDecoder.rawSupport()
        assumeTrue("WIC could not be asked about raw here", support != null)
        val bindings = WicBindings.load()
        val decodes = runCatching {
            bindings.decodeArgb(RawProbeSample.bytes(), WicImageDecoder.GUID_CONTAINER_FORMAT_RAW) { w, h -> maxOf(w, h) }
        }.isSuccess
        assertEquals(decodes, support == WicImageDecoder.RawSupport.OK, "probe said $support")
        assertSame(support, WicImageDecoder.rawSupport(), "cached")
    }

    /** The probe's "no": bytes the raw decoder cannot read are what a PC without the extension answers for any raw. */
    @Test
    fun theRawProbeSaysMissingWhenTheRawDecoderCannotDecode() {
        assumeTrue("needs Windows: WIC", isWindows)
        val bindings = WicBindings.load()
        // ⚠ A registered raw decoder that fails to start throws here instead of answering.
        val registered = runCatching { bindings.hasDecoderFor(WicImageDecoder.GUID_CONTAINER_FORMAT_RAW) }.getOrDefault(false)
        assumeTrue("no working raw decoder registered here", registered)
        assertEquals(WicImageDecoder.RawSupport.MISSING_RAW_EXTENSION, WicImageDecoder.probeRaw(bindings, png(40, 40)))
        assertEquals(
            WicImageDecoder.RawSupport.MISSING_RAW_EXTENSION,
            WicImageDecoder.probeRaw(bindings, RawProbeSample.bytes().copyOf(200)),
            "a DNG cut off before its pixels",
        )
    }

    /** A raw no codec here reads is no image — never a throw, never a stamp. */
    @Test
    fun aRawNoCodecReadsIsNoImage() {
        assumeTrue("needs Windows: WIC", isWindows)
        val headerOnly = RawProbeSample.bytes().copyOf(200)
        assertTrue(WicImageDecoder.decode(headerOnly) !is WicImageDecoder.Outcome.Decoded)
        // A TIFF header and nothing behind it: WIC's TIFF decoder claims it and fails it (Failed, not NoCodec).
        val notARaw = "II*\u0000 not a camera raw at all".encodeToByteArray()
        assertTrue(WicImageDecoder.decode(notARaw) !is WicImageDecoder.Outcome.Decoded)
        assertEquals(null, WicImageDecoder.decodeUprightBgra(notARaw))
        assertEquals(WicImageDecoder.Outcome.NoCodec, WicImageDecoder.decode("no header at all".encodeToByteArray()))
    }

    /** A TIFF is offered to the raw decoder first; a plain one it refuses still decodes as itself. */
    @Test
    fun aPlainTiffStillDecodesAsItself() {
        assumeTrue("needs Windows: WIC", isWindows)
        val pixels = IntArray(40 * 30) { i -> RawProbeSample.quadrant(i % 40, i / 40, 40, 30) or 0xFF000000.toInt() }
        val image = decoded(WicImageDecoder.decode(tiff(40, 30, pixels)))
        assertEquals(40 to 30, image.width to image.height)
        assertEquals(pixels.toList(), image.argb.toList())
    }

    /** A caller that knows it holds a raw gets the raw decoder or nothing — never another decoder's IFD 0 stamp. */
    @Test
    fun decodeCameraRawUsesTheRawDecoderOnly() {
        assumeTrue("needs Windows: WIC", isWindows)
        assertTrue(WicImageDecoder.decodeCameraRaw(tiff(40, 30)) !is WicImageDecoder.Outcome.Decoded, "a plain TIFF is no raw")
        assertTrue(WicImageDecoder.decodeCameraRaw(png(40, 30)) !is WicImageDecoder.Outcome.Decoded)
        assertEquals(WicImageDecoder.Outcome.NoCodec, WicImageDecoder.decodeCameraRaw(ByteArray(0)))
        assumeRaw()
        val image = decoded(WicImageDecoder.decodeCameraRaw(RawFixtures.withPreview(400, 300, RED, 160, 120, BLUE), maxLongEdge = 200))
        assertEquals(200 to 150, image.width to image.height)
        assertDominant(image.argb[75 * 200 + 100], 16, "developed from the raw: red")
    }

    @Test
    fun offWindowsThereIsNoRawDecode() {
        assumeTrue("the off-Windows half", !isWindows)
        assertEquals(WicImageDecoder.Outcome.Failed, WicImageDecoder.decodeCameraRaw(RawFixtures.quadrants()))
        assertEquals(null, WicImageDecoder.rawSupport())
    }

    @Test
    fun theHeaderReadsFindADngAndNothingElse() {
        assertTrue(WicBindings.isDng(RawProbeSample.bytes()))
        assertTrue(WicBindings.isDng(RawFixtures.withPreview(64, 32, RED, 64, 32, BLUE)))
        assertTrue(WicBindings.isTiff(tiff(8, 8)))
        assertFalse(WicBindings.isDng(tiff(8, 8)), "a TIFF without DNGVersion")
        assertFalse(WicBindings.isTiff(png(8, 8)))
        assertFalse(WicBindings.isDng(png(8, 8)))
        // Untrusted bytes: every truncation is "no", never a throw.
        val dng = RawProbeSample.bytes()
        for (n in 0..64) WicBindings.isDng(dng.copyOf(n))
        assertFalse(WicBindings.isDng(byteArrayOf('I'.code.toByte(), 'I'.code.toByte(), 42, 0, -1, -1, -1, 127)))
    }

    @Test
    fun theRawProbeImageIsAFreshCopyEachTimeAndBigEnough() {
        val first = RawProbeSample.bytes()
        first[0] = 0x7F
        assertNotEquals(first.toList(), RawProbeSample.bytes().toList())
        assertTrue(WicBindings.isDng(RawProbeSample.bytes()))
        assertTrue(RawProbeSample.MIN_EDGE >= 32, "Microsoft's raw decoder refuses a 16 x 16 raw")
    }

    @Test
    fun rawIdsAndSlotsAreTheSdks() {
        assertEquals("FE99CE60-F19C-433C-A3AE-00ACEFA9CA21", WicImageDecoder.GUID_CONTAINER_FORMAT_RAW)
        assertEquals("F3FF6D0D-38C0-41C4-B1FE-1F3824F17B84", WicImageDecoder.GUID_CONTAINER_FORMAT_ADNG)
        assertEquals(4, WicBindings.DECODER_INITIALIZE)
        assertEquals(5, WicBindings.DECODER_GET_CONTAINER_FORMAT)
        assertEquals(9, WicBindings.DECODER_GET_PREVIEW)
    }

    private fun decoded(outcome: WicImageDecoder.Outcome): WicImageDecoder.Image =
        assertIs<WicImageDecoder.Outcome.Decoded>(outcome, "expected a decode, got $outcome").image

    private fun assertQuadrants(width: Int, height: Int, at: (Int, Int) -> Int) {
        assertDominant(at(width / 4, height / 4), 16, "top-left is red")
        assertDominant(at(3 * width / 4, height / 4), 8, "top-right is green")
        assertDominant(at(width / 4, 3 * height / 4), 0, "bottom-left is blue")
    }

    private fun assertDominant(pixel: Int, shift: Int, message: String) {
        val channel = (pixel ushr shift) and 0xFF
        val others = listOf(16, 8, 0).filter { it != shift }.map { (pixel ushr it) and 0xFF }
        assertTrue(channel > 180 && others.all { it < 80 }, "$message: 0x%08X".format(pixel))
    }

    private fun png(width: Int, height: Int): ByteArray = encode(width, height, "png")

    private fun tiff(width: Int, height: Int, pixels: IntArray? = null): ByteArray = encode(width, height, "tiff", pixels)

    private fun encode(width: Int, height: Int, format: String, pixels: IntArray? = null): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        if (pixels != null) image.setRGB(0, 0, width, height, pixels, 0, width)
        return ByteArrayOutputStream().also { assertTrue(ImageIO.write(image, format, it)) }.toByteArray()
    }

    private companion object {
        const val RED = 0xFF0000
        const val BLUE = 0x0000FF
    }
}
