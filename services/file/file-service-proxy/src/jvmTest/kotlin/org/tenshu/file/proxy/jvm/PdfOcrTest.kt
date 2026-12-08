package org.tenshu.file.proxy.jvm

import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.tenshu.file.proxy.OcrPiece
import org.tenshu.file.proxy.PageOcr
import org.tenshu.file.proxy.TextExtraction
import org.tenshu.file.proxy.TextKind
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [PdfBoxTextExtractor] with a [PageOcr] (`drive-content-search.md` CS-5a, §18): the text layer
 * first, the engine for each page that has none. ⚠ An engine fake here, so each case states what the
 * engine said; `VisionScannedPdfTest` in `:control-desktop` runs the real one on a Mac.
 */
class PdfOcrTest {

    /** Answers [answer] for every page, counts the pages, and remembers each page's size. */
    private class FakeOcr(private val answer: (Int) -> List<OcrPiece> = { listOf(piece("Scanned page $it")) }) : PageOcr {
        override val id = "fake1"
        val sizes = ArrayList<Pair<Int, Int>>()
        var onRead: () -> Unit = {}
        override fun read(width: Int, height: Int, argb: IntArray): List<OcrPiece> {
            assertEquals(width * height, argb.size)
            sizes += width to height
            onRead()
            return answer(sizes.size)
        }
    }

    private companion object {
        fun piece(text: String, top: Double = 100.0) = OcrPiece(text, 1f, 50.0, top, 400.0, 30.0)
    }

    /** One page per entry: text for a text layer, `""` for a page with nothing on it. */
    private fun pdf(vararg pages: String, size: PDRectangle = PDRectangle.A4): ByteArray =
        PDDocument().use { document ->
            pages.forEach { text ->
                val page = PDPage(size).also(document::addPage)
                if (text.isNotEmpty()) {
                    PDPageContentStream(document, page).use { stream ->
                        stream.beginText()
                        stream.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA), 12f)
                        stream.newLineAtOffset(72f, 700f)
                        stream.showText(text)
                        stream.endText()
                    }
                }
            }
            ByteArrayOutputStream().also(document::save).toByteArray()
        }

    private fun text(extraction: TextExtraction): TextExtraction.Text = assertIs<TextExtraction.Text>(extraction, "$extraction")

    @Test
    fun aPageWithATextLayer_isNeverGivenToTheEngine() {
        val ocr = FakeOcr()
        val read = text(PdfBoxTextExtractor(ocr = ocr).extract(pdf("Invoice 12", "Total 45.90 EUR"), cutShort = false))
        assertEquals(0, ocr.sizes.size)
        assertTrue("Total 45.90 EUR" in read.text, read.text)
        // ⚠ Its text is the text layer's: withdrawing OCR must not delete it (CS5-D6).
        assertNull(read.kind)
    }

    @Test
    fun aScannedPage_isRead_inPageOrder_andTheDocumentIsOcrText() {
        val ocr = FakeOcr()
        val read = text(PdfBoxTextExtractor(ocr = ocr).extract(pdf("Cover letter", "", "Appendix"), cutShort = false))
        assertEquals(1, ocr.sizes.size)
        val cover = read.text.indexOf("Cover letter")
        val scan = read.text.indexOf("Scanned page 1")
        assertTrue(cover in 0 until scan && scan < read.text.indexOf("Appendix"), read.text)
        assertEquals(TextKind.OCR, read.kind)
    }

    /**
     * ⚠⚠ CS5-D10: a document with a text layer has its amounts read from that layer alone, as a
     * device without OCR reads it; a scan with none has them from the engine.
     */
    @Test
    fun theTextAmountsAreReadFrom_isTheTextLayer_whenTheDocumentHasOne() {
        val mixed = text(PdfBoxTextExtractor(ocr = FakeOcr()).extract(pdf("Total 12.00 EUR", ""), cutShort = false))
        assertTrue("Scanned page 1" in mixed.text, mixed.text)
        assertEquals("Total 12.00 EUR", mixed.mentionText?.trim())
        val scan = text(PdfBoxTextExtractor(ocr = FakeOcr()).extract(pdf("", ""), cutShort = false))
        assertNull(scan.mentionText)
        assertEquals(TextKind.OCR, scan.kind)
    }

    /** ⚠ A scan the engine finds nothing on is no text, as under the plain reader: never OCR text. */
    @Test
    fun aScanTheEngineReadsNothingOn_isNotOcrText() {
        val read = text(PdfBoxTextExtractor(ocr = FakeOcr { emptyList() }).extract(pdf("Cover", ""), cutShort = false))
        assertNull(read.kind)
        assertNull(read.mentionText)
    }

    @Test
    fun aPageOfOnlyWhitespaceOrPunctuation_isAScan_butADigitIsText() {
        val ocr = FakeOcr()
        PdfBoxTextExtractor(ocr = ocr).extract(pdf("  -  ", "7"), cutShort = false)
        assertEquals(1, ocr.sizes.size)
    }

    @Test
    fun withoutAnEngine_aScanIsStillNoText() {
        val read = text(PdfBoxTextExtractor().extract(pdf("", ""), cutShort = false))
        assertTrue(read.text.isBlank())
        assertNull(read.kind)
    }

    @Test
    fun theStamp_saysWhetherAndWhichEngineCouldRead() {
        val plain = PdfBoxTextExtractor()
        val withOcr = PdfBoxTextExtractor(ocr = FakeOcr())
        assertEquals("pdfTextLayer", plain.id)
        assertNotEquals(plain.id, withOcr.id)
        assertTrue("fake1" in withOcr.id, withOcr.id)
        assertEquals(TextKind.TEXT_LAYER, withOcr.kind)
    }

    @Test
    fun anEngineThatFails_isNotNow_neverAFailureStampedOnTheDocument() {
        val ocr = object : PageOcr {
            override val id = "broken"
            override fun read(width: Int, height: Int, argb: IntArray): List<OcrPiece> = throw IllegalStateException("Vision failed")
        }
        assertIs<TextExtraction.NotNow>(PdfBoxTextExtractor(ocr = ocr).extract(pdf("Cover", ""), cutShort = false))
    }

    @Test
    fun pagesPastTheOcrCap_areNotRead_andTheResultSaysSo() {
        val ocr = FakeOcr()
        val read = text(PdfBoxTextExtractor(ocr = ocr, maxOcrPages = 2).extract(pdf("", "", "Typed", ""), cutShort = false))
        assertEquals(2, ocr.sizes.size)
        assertTrue(read.truncated)
        // A page with a text layer costs no OCR, so it is read; the fourth page is past the cap.
        assertTrue("Scanned page 2\nTyped" in read.text, read.text)
        assertFalse("Scanned page 3" in read.text, read.text)
        val under = text(PdfBoxTextExtractor(ocr = FakeOcr(), maxOcrPages = 2).extract(pdf("", ""), cutShort = false))
        assertFalse(under.truncated)
    }

    @Test
    fun onceAPageIsRead_theDocumentHasTheOcrBudget() {
        var now = 0L
        val ocr = FakeOcr().apply { onRead = { now += 50 } }
        val extractor = PdfBoxTextExtractor(budgetMillis = 10, ocrBudgetMillis = 1_000, nowMillis = { now }, ocr = ocr)
        val read = text(extractor.extract(pdf("", "", ""), cutShort = false))
        assertEquals(3, ocr.sizes.size)
        assertFalse(read.truncated)
        // And the OCR budget bounds it too.
        now = 0
        val tight = text(PdfBoxTextExtractor(budgetMillis = 10, ocrBudgetMillis = 60, nowMillis = { now }, ocr = FakeOcr().apply { onRead = { now += 50 } })
            .extract(pdf("", "", ""), cutShort = false))
        assertTrue(tight.truncated)
    }

    @Test
    fun aPageIsRenderedAt200Dpi_andAHugeOneIsCappedAtItsLongEdge() {
        val ocr = FakeOcr()
        PdfBoxTextExtractor(ocr = ocr).extract(pdf(""), cutShort = false)
        val (width, height) = ocr.sizes.single()
        // A4 is 8.27 × 11.69 in.
        assertTrue(width in 1640..1660 && height in 2330..2345, "$width × $height")

        val huge = FakeOcr()
        PdfBoxTextExtractor(ocr = huge).extract(pdf("", size = PDRectangle(14_400f, 7_200f)), cutShort = false)
        val (hugeWidth, hugeHeight) = huge.sizes.single()
        assertTrue(hugeWidth <= PdfBoxTextExtractor.MAX_OCR_EDGE.toInt() && hugeHeight in 1490..1510, "$hugeWidth × $hugeHeight")
    }

    @Test
    fun aPageWithNoArea_isNoText_andNeverRendered() {
        val ocr = FakeOcr()
        val read = text(PdfBoxTextExtractor(ocr = ocr).extract(pdf("", size = PDRectangle(0f, 0f)), cutShort = false))
        assertEquals(0, ocr.sizes.size)
        assertTrue(read.text.isBlank())
    }
    /**
     * ⚠⚠ Measured on real scans (`drive-content-search.md` §18.3): a scanner's layered PDF keeps its
     * text as a JBIG2-masked layer, and without this ImageIO plugin PDFBox draws that layer as
     * nothing — every such scan read as a blank page, silently. Pinned here, where the reader renders.
     */
    @Test
    fun theJbig2ReaderIsOnTheRuntimeClasspath() {
        assertTrue(javax.imageio.ImageIO.getImageReadersByFormatName("jbig2").hasNext(), "no JBIG2 ImageIO reader: layered scans render blank")
    }
}
