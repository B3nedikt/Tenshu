package org.tenshu.file.proxy

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.os.Build
import android.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.CRC32
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Android's OCR readers on the real framework (`drive-content-search.md` §26.7): what they hand the
 * engine, and what they make of its answer. The engine is a fake that records each page: the model
 * itself is the inference module's to test.
 *
 * Run: `./gradlew :file-service-proxy:connectedAndroidDeviceTest`; the text-layer cases need Android 15.
 */
@RunWith(AndroidJUnit4::class)
class AndroidOcrTextExtractorsTest {

    private class Page(val width: Int, val height: Int, val argb: IntArray) {
        fun at(x: Int, y: Int): Int = argb[y * width + x]
    }

    private class FakeOcr(private val answer: String = "TOTAL 9.99", private val fails: Boolean = false) : PageOcr {
        val pages = mutableListOf<Page>()
        override val id: String = "fake1"
        override fun read(width: Int, height: Int, argb: IntArray): List<OcrPiece> {
            pages += Page(width, height, argb.copyOf())
            if (fails) error("the engine broke")
            return if (answer.isEmpty()) emptyList() else listOf(OcrPiece(answer, 0.9f, 10.0, 10.0, 200.0, 20.0))
        }
    }

    private fun png(bitmap: Bitmap): ByteArray = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()

    /** A `width × height` image, its left half black and its right half white. */
    private fun halves(width: Int, height: Int): Bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
        eraseColor(Color.WHITE)
        for (y in 0 until height) for (x in 0 until width / 2) setPixel(x, y, Color.BLACK)
    }

    private fun isDark(argb: Int) = (argb and 0xFF) < 64
    private fun isWhite(argb: Int) = argb == 0xFFFFFFFF.toInt()

    @Test
    fun aPhotoStoredSideways_isReadUpright() {
        // EXIF 6: the stored image is turned a quarter clockwise to be shown, so its left goes to the top.
        val scratch = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "exif-test.jpg")
        try {
            scratch.outputStream().use { halves(400, 200).compress(Bitmap.CompressFormat.JPEG, 95, it) }
            ExifInterface(scratch.absolutePath).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
                saveAttributes()
            }
            val ocr = FakeOcr()
            val read = assertIs<TextExtraction.Text>(AndroidImageOcrTextExtractor(ocr).extract(scratch.readBytes(), cutShort = false))
            val page = ocr.pages.single()
            assertEquals(200 to 400, page.width to page.height, "turned upright")
            assertTrue(isDark(page.at(100, 20)) && !isDark(page.at(100, 380)), "the stored left is the shown top")
            assertTrue("TOTAL 9.99" in read.text)
            assertEquals(TextKind.OCR, read.kind)
            assertTrue(read.mentionsNeedATotal, "an image's amounts count only on a receipt (CS5-D13)")
        } finally {
            scratch.delete()
        }
    }

    @Test
    fun anImage_isReadGrey_onWhite() {
        val transparent = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.TRANSPARENT) }
        val red = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val ocr = FakeOcr()
        AndroidImageOcrTextExtractor(ocr).extract(png(transparent), cutShort = false)
        AndroidImageOcrTextExtractor(ocr).extract(png(red), cutShort = false)
        assertTrue(ocr.pages[0].argb.all(::isWhite), "a transparent image is drawn on white")
        val c = ocr.pages[1].at(5, 5)
        assertTrue((c shr 16 and 0xFF) == (c and 0xFF) && (c shr 8 and 0xFF) == (c and 0xFF) && (c and 0xFF) in 60..90, "red is read as its grey: ${Integer.toHexString(c)}")
    }

    @Test
    fun aLargeImage_isReadAtTheCap() {
        val ocr = FakeOcr()
        AndroidImageOcrTextExtractor(ocr).extract(png(halves(7000, 70)), cutShort = false)
        assertEquals(OcrImages.MAX_EDGE, ocr.pages.single().width)
    }

    @Test
    fun anImageDeclaringTooManyPixels_isRefused_beforeItIsRead() {
        val bytes = png(halves(8, 8))
        // IHDR's width and height sit at 16..23, its CRC at 29..32: declare 10 000 × 10 000.
        for ((offset, value) in listOf(16 to 10_000, 20 to 10_000)) for (i in 0 until 4) bytes[offset + i] = (value shr (24 - 8 * i)).toByte()
        val crc = CRC32().apply { update(bytes, 12, 17) }.value
        for (i in 0 until 4) bytes[29 + i] = (crc shr (24 - 8 * i)).toByte()
        val ocr = FakeOcr()
        assertIs<TextExtraction.Failed>(AndroidImageOcrTextExtractor(ocr).extract(bytes, cutShort = false))
        assertTrue(ocr.pages.isEmpty())
    }

    @Test
    fun anImage_theEngineFailsOn_isNotNow_andOneWithNoText_isNoText() {
        assertIs<TextExtraction.NotNow>(AndroidImageOcrTextExtractor(FakeOcr(fails = true)).extract(png(halves(40, 40)), cutShort = false))
        val blank = assertIs<TextExtraction.Text>(AndroidImageOcrTextExtractor(FakeOcr("")).extract(png(halves(40, 40)), cutShort = false))
        assertEquals("", blank.text)
        assertNotEquals(TextKind.OCR, blank.kind, "no text is never OCR text (CS5-D11)")
        assertIs<TextExtraction.Failed>(AndroidImageOcrTextExtractor(FakeOcr()).extract(byteArrayOf(1, 2, 3), cutShort = false))
    }

    /** One page per entry: a string is drawn as text, `null` is a scan (a black box at 72–300 × 72–120 pt, no text). */
    private fun pdf(vararg pages: String?): ByteArray {
        val document = PdfDocument()
        try {
            pages.forEachIndexed { index, line ->
                val page = document.startPage(PdfDocument.PageInfo.Builder(595, 842, index + 1).create())
                if (line == null) {
                    page.canvas.drawRect(72f, 72f, 300f, 120f, Paint().apply { color = Color.BLACK })
                } else {
                    page.canvas.drawText(line, 72f, 100f, Paint().apply { textSize = 12f })
                }
                document.finishPage(page)
            }
            return ByteArrayOutputStream().also(document::writeTo).toByteArray()
        } finally {
            document.close()
        }
    }

    @Test
    fun aScannedPage_isReadFromPixels_andATextPageFromItsLayer() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM)
        val ocr = FakeOcr()
        val read = assertIs<TextExtraction.Text>(AndroidPdfOcrTextExtractor(ocr).extract(pdf(null, "Invoice 7"), cutShort = false))
        val page = ocr.pages.single()
        assertEquals(AndroidPdfOcrTextExtractor.renderSize(595, 842)!!.toList(), listOf(page.width, page.height))
        assertTrue(isDark(page.at(400, 250)) && isWhite(page.at(5, 5)), "the page is drawn on white")
        assertTrue("TOTAL 9.99" in read.text && "Invoice 7" in read.text, read.text)
        assertEquals(TextKind.OCR, read.kind)
        // ⚠⚠ CS5-D10: a document with a text layer has its amounts from that layer alone.
        assertTrue(read.mentionText != null && "Invoice 7" in read.mentionText!! && "TOTAL" !in read.mentionText!!, "${read.mentionText}")
    }

    @Test
    fun aDocumentWithText_isNeverReadFromPixels() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM)
        val ocr = FakeOcr()
        val read = assertIs<TextExtraction.Text>(AndroidPdfOcrTextExtractor(ocr).extract(pdf("Invoice 7", "Total 3.00"), cutShort = false))
        assertTrue(ocr.pages.isEmpty())
        assertNotEquals(TextKind.OCR, read.kind)
    }

    @Test
    fun withoutTheTextLayer_everyPageIsReadFromPixels_underItsOwnId() {
        val ocr = FakeOcr()
        val pixelsOnly = AndroidPdfOcrTextExtractor(ocr, readsTextLayer = false)
        val read = assertIs<TextExtraction.Text>(pixelsOnly.extract(pdf("Invoice 7", null), cutShort = false))
        assertEquals(2, ocr.pages.size)
        assertEquals(TextKind.OCR, read.kind)
        assertNull(read.mentionText, "no layer was read, so the amounts are the pixels'")
        assertNotEquals(AndroidPdfOcrTextExtractor(ocr, readsTextLayer = true).id, pixelsOnly.id, "a phone that gains the layer reads again")
    }

    @Test
    fun scansPastTheOcrCap_areNotRead_andTheDocumentSaysSo() {
        val ocr = FakeOcr()
        val read = assertIs<TextExtraction.Text>(AndroidPdfOcrTextExtractor(ocr, maxOcrPages = 1, readsTextLayer = false).extract(pdf(null, null, null), cutShort = false))
        assertEquals(1, ocr.pages.size)
        assertTrue(read.truncated)
    }

    @Test
    fun anEngineFailure_isNotNow_andAPasswordIsFailed() {
        assertIs<TextExtraction.NotNow>(AndroidPdfOcrTextExtractor(FakeOcr(fails = true), readsTextLayer = false).extract(pdf(null), cutShort = false))
        assertIs<TextExtraction.Failed>(AndroidPdfOcrTextExtractor(FakeOcr()).extract("not a pdf".encodeToByteArray(), cutShort = false))
    }
}
