package app.tenshu.control.inference

import app.tenshu.control.di.ocrTextExtractors
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory
import org.tenshu.file.proxy.TextExtraction
import org.tenshu.file.proxy.TextKind
import org.tenshu.file.proxy.jvm.PdfBoxTextExtractor
import org.tenshu.file.proxy.jvm.VisionPageOcr
import java.awt.Color
import java.awt.Font
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A scanned PDF read by the real engine (`drive-content-search.md` CS-5a, §18): PDFBox renders the
 * page, Vision reads it over FFM, `OcrLayout` rebuilds the lines.
 *
 * ⚠⚠ Here and not in `:file-service-proxy`: that module's tests run on JDK 17, which has no FFM, so
 * [VisionPageOcr.isAvailable] is false there. [visionRunsOnEveryMac] fails if this ever stops running.
 */
class VisionScannedPdfTest {

    /** What `ocrTextExtractors()` answers in the graph, resolved the way any binding is. */
    private class OcrSet(val extractors: org.tenshu.file.proxy.TextExtractors?)

    /** An A4 PDF whose one page is a picture of a receipt's lines: no text layer at all. */
    private fun scannedReceipt(): ByteArray {
        val scan = BufferedImage(1654, 2339, BufferedImage.TYPE_INT_RGB)
        scan.createGraphics().apply {
            color = Color.WHITE
            fillRect(0, 0, scan.width, scan.height)
            color = Color.BLACK
            font = Font(Font.SANS_SERIF, Font.PLAIN, 48)
            drawString("RECHNUNG Nr. 4711", 150, 300)
            drawString("Gesamtbetrag", 150, 900)
            drawString("45,90 EUR", 1100, 900)
            dispose()
        }
        return PDDocument().use { document ->
            val page = PDPage(PDRectangle.A4).also(document::addPage)
            PDPageContentStream(document, page).use { stream ->
                stream.drawImage(LosslessFactory.createFromImage(document, scan), 0f, 0f, PDRectangle.A4.width, PDRectangle.A4.height)
            }
            ByteArrayOutputStream().also(document::save).toByteArray()
        }
    }

    @Test
    fun aScannedPdf_isReadByVision_intoLinesTheAmountRulesRead() {
        if (!VisionPageOcr.isAvailable) return
        val bytes = scannedReceipt()
        // The premise: PDFBox alone finds nothing in it.
        assertTrue(Loader.loadPDF(bytes).use { org.apache.pdfbox.text.PDFTextStripper().getText(it) }.isBlank())

        val read = assertIs<TextExtraction.Text>(PdfBoxTextExtractor(ocr = VisionPageOcr).extract(bytes, cutShort = false))
        assertEquals(TextKind.OCR, read.kind)
        assertTrue("RECHNUNG" in read.text, read.text)
        // The price stands in a column: one line, set off by the gap the amount rules read as one.
        assertTrue(Regex("""Gesamtbetrag {2,}45,90 EUR""").containsMatchIn(read.text), read.text)
        assertTrue(read.text.indexOf("RECHNUNG") < read.text.indexOf("Gesamtbetrag"), read.text)
    }

    /** The production desktop binding, on the JDK the app ships with: on a Mac it holds the Vision reader. */
    @Test
    fun theDesktopGraphBindsTheVisionReaderOnAMac() {
        if (!VisionPageOcr.isAvailable) return
        val root = kotlin.io.path.createTempDirectory("ocr-graph").toFile()
        val koin = org.koin.dsl.koinApplication {
            modules(
                app.tenshu.control.di.buildProxyModule(),
                app.tenshu.control.di.buildPlatformProxyModule(),
                org.koin.dsl.module {
                    single<org.tenshu.core.common.proxy.FileDatabase> { org.tenshu.core.common.proxy.JvmFileDatabase(java.io.File(root, "content")) }
                    factory { OcrSet(ocrTextExtractors()) }
                },
            )
        }.koin
        try {
            val vision = "pdfOcr-vision${app.tenshu.macos.MacTextVision.REVISION}"
            val bound = koin.get<List<org.tenshu.file.proxy.TextExtractor>>(org.koin.core.qualifier.named(app.tenshu.control.di.PLATFORM_OCR_TEXT_EXTRACTORS))
            assertEquals(listOf(vision), bound.map { it.id })
            // ⚠⚠ The set the walk uses: the OCR reader must come first, or the plain one claims every PDF.
            val set = assertNotNull(koin.get<OcrSet>().extractors)
            assertEquals(vision, set.forName("Scan.PDF")?.id)
            assertEquals("plainText", set.forName("notes.txt")?.id)
        } finally {
            koin.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun visionRunsOnEveryMac() {
        if (!System.getProperty("os.name").orEmpty().startsWith("Mac", ignoreCase = true)) return
        assertTrue(VisionPageOcr.isAvailable, "macOS with FFM must run Vision, or the case above is vacuous")
    }
}
