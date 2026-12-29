package org.tenshu.file.proxy.jvm

import org.tenshu.file.proxy.OcrPiece
import org.tenshu.file.proxy.PageOcr
import org.tenshu.file.proxy.TextExtraction
import org.tenshu.file.proxy.TextKind
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [ImageOcrTextExtractor] (`drive-content-search.md` CS-5b, §19) with an engine fake: each case
 * states what the engine said. `VisionScannedPdfTest` in `:control-desktop` runs Vision on a Mac.
 */
class ImageOcrTest {

    private class FakeOcr(private val answer: () -> List<OcrPiece> = { listOf(OcrPiece("Summe 45,90 EUR", 1f, 10.0, 10.0, 300.0, 30.0)) }) : PageOcr {
        override val id = "fake1"
        val sizes = ArrayList<Pair<Int, Int>>()
        override fun read(width: Int, height: Int, argb: IntArray): List<OcrPiece> {
            assertEquals(width * height, argb.size)
            sizes += width to height
            return answer()
        }
    }

    /** Counts its decodes, and answers [image] for anything. */
    private class FakeDecoder(private val image: BufferedImage?) : JvmImageDecoder {
        var decodes = 0
        override fun decode(bytes: ByteArray, fileName: String): BufferedImage? {
            decodes++
            return image
        }
    }

    private fun png(width: Int, height: Int, type: Int = BufferedImage.TYPE_INT_RGB): ByteArray =
        ByteArrayOutputStream().also { ImageIO.write(BufferedImage(width, height, type), "png", it) }.toByteArray()

    private fun text(extraction: TextExtraction): TextExtraction.Text = assertIs<TextExtraction.Text>(extraction, "$extraction")

    @Test
    fun itReadsCameraAndScreenshotFormats_andNothingElse() {
        val reader = ImageOcrTextExtractor(FakeOcr())
        for (name in listOf("a.jpg", "b.JPEG", "c.png", "IMG_1.HEIC", "d.heif")) assertTrue(reader.handles(name), name)
        for (name in listOf("a.gif", "b.pdf", "c.txt", "jpg", "d.jpg.zip")) assertFalse(reader.handles(name), name)
    }

    @Test
    fun anImagesText_isOcrText_whoseAmountsNeedATotal() {
        val read = text(ImageOcrTextExtractor(FakeOcr()).extract(png(400, 300), cutShort = false))
        assertEquals("Summe 45,90 EUR", read.text)
        assertEquals(TextKind.OCR, read.kind)
        assertTrue(read.mentionsNeedATotal)
        assertNull(read.mentionText)
    }

    /** ⚠ CS5-D11: an image with no text in it is no text, never OCR text, and asks nothing of the pass. */
    @Test
    fun anImageWithNoText_isNoText() {
        val read = text(ImageOcrTextExtractor(FakeOcr { emptyList() }).extract(png(400, 300), cutShort = false))
        assertEquals("", read.text)
        assertNull(read.kind)
        assertFalse(read.mentionsNeedATotal)
    }

    @Test
    fun theEngineReadsItGrey_withItsLongEdgeCapped_andASmallImageIsNotEnlarged() {
        val large = FakeOcr()
        ImageOcrTextExtractor(large).extract(png(6000, 1500), cutShort = false)
        assertEquals(ImageOcrTextExtractor.MAX_EDGE.toInt() to 750, large.sizes.single())
        val small = FakeOcr()
        ImageOcrTextExtractor(small).extract(png(320, 200), cutShort = false)
        assertEquals(320 to 200, small.sizes.single())
    }

    /** ⚠ A transparent background is read as paper, white: black would hide dark text on it. */
    @Test
    fun aTransparentImage_isReadOnWhite() {
        var corner = 0
        val ocr = object : PageOcr {
            override val id = "probe"
            override fun read(width: Int, height: Int, argb: IntArray): List<OcrPiece> {
                corner = argb[0]
                return emptyList()
            }
        }
        ImageOcrTextExtractor(ocr).extract(png(50, 50, BufferedImage.TYPE_INT_ARGB), cutShort = false)
        assertEquals(0xFFFFFFFF.toInt(), corner)
    }

    @Test
    fun anEngineThatFails_isNotNow() {
        val broken = object : PageOcr {
            override val id = "broken"
            override fun read(width: Int, height: Int, argb: IntArray): List<OcrPiece> = throw IllegalStateException("Vision failed")
        }
        assertIs<TextExtraction.NotNow>(ImageOcrTextExtractor(broken).extract(png(100, 100), cutShort = false))
    }

    @Test
    fun notAnImage_tooLargeAFile_areFailures() {
        val ocr = FakeOcr()
        assertIs<TextExtraction.Failed>(ImageOcrTextExtractor(ocr, 1 shl 20, FakeDecoder(null)).extract("not an image".encodeToByteArray(), cutShort = false))
        assertIs<TextExtraction.Failed>(ImageOcrTextExtractor(ocr).extract(png(10, 10), cutShort = true))
        assertEquals(0, ocr.sizes.size)
    }

    /** ⚠⚠ A header declaring too many pixels is refused before anything is decoded. */
    @Test
    fun tooManyPixels_isRefused_beforeTheDecode() {
        val decoder = FakeDecoder(BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB))
        // 8000 × 8000 is 64 megapixels; one bit each, so the file is small.
        val huge = png(8000, 8000, BufferedImage.TYPE_BYTE_BINARY)
        val read = ImageOcrTextExtractor(FakeOcr(), 32 shl 20, decoder).extract(huge, cutShort = false)
        assertIs<TextExtraction.Failed>(read)
        assertEquals(0, decoder.decodes)
    }

    /** A format ImageIO cannot size (HEIC) is checked once macOS has decoded it. */
    @Test
    fun tooManyDecodedPixels_isRefused_too() {
        val ocr = FakeOcr()
        val decoder = FakeDecoder(BufferedImage(8000, 8000, BufferedImage.TYPE_BYTE_BINARY))
        assertIs<TextExtraction.Failed>(ImageOcrTextExtractor(ocr, 32 shl 20, decoder).extract("ftypheic".encodeToByteArray(), cutShort = false))
        assertEquals(0, ocr.sizes.size)
    }

    @Test
    fun theStamp_namesTheEngine_andIsNotThePdfReaders() {
        val reader = ImageOcrTextExtractor(FakeOcr())
        assertTrue("fake1" in reader.id, reader.id)
        // ⚠ And the layout's version: other lines from the same pieces must read every image again.
        assertTrue("layout${org.tenshu.file.proxy.OcrLayout.VERSION}" in reader.id, reader.id)
        assertTrue("layout${org.tenshu.file.proxy.OcrLayout.VERSION}" in PdfBoxTextExtractor(ocr = FakeOcr()).id)
        assertNotEquals(PdfBoxTextExtractor(ocr = FakeOcr()).id, reader.id)
    }
}
