package app.tenshu.control.inference

import app.tenshu.control.di.ocrTextExtractors
import app.tenshu.macos.MacTextVision
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory
import org.junit.Assume.assumeTrue
import org.tenshu.file.proxy.TextExtraction
import org.tenshu.file.proxy.TextKind
import org.tenshu.file.proxy.jvm.ImageOcrTextExtractor
import org.tenshu.file.proxy.jvm.PdfBoxTextExtractor
import org.tenshu.file.proxy.jvm.VisionPageOcr
import java.awt.Color
import java.awt.Font
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.ValueLayout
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

    /**
     * Skips the case only when this process runs under a seatbelt sandbox (`sandbox-exec`, an agent's
     * or CI's sandboxed shell, and every Gradle daemon and test JVM it starts) that denies the lookup
     * of [NEURAL_ENGINE_SERVICE], and Vision fails a blank probe page. Without that service Vision
     * fails every request.
     *
     * ⚠ Any other probe failure fails the case: unsandboxed, or sandboxed with the service allowed, a
     * Vision that cannot read a blank page is broken, and the error names why.
     */
    private fun assumeNoSandboxDeniesVision() {
        val failure = try {
            MacTextVision.recognize(64, 64, IntArray(64 * 64) { -1 })
            return
        } catch (failure: Exception) {
            failure
        }
        assumeTrue(
            "this process's sandbox denies mach-lookup of $NEURAL_ENGINE_SERVICE and Vision fails without it " +
                "(${failure.message}); run the test from an unsandboxed shell",
            !sandboxDeniesMachLookup(NEURAL_ENGINE_SERVICE),
        )
        throw AssertionError("Vision failed a blank probe page, and no sandbox denies it $NEURAL_ENGINE_SERVICE", failure)
    }

    /**
     * `sandbox_check(getpid(), "mach-lookup", SANDBOX_FILTER_GLOBAL_NAME, service)` from libSystem:
     * true when this process's sandbox profile denies looking up [service]. Unsandboxed, it is false.
     */
    private fun sandboxDeniesMachLookup(service: String): Boolean {
        val linker = Linker.nativeLinker()
        val check = linker.defaultLookup().find("sandbox_check").orElse(null) ?: return false
        val handle = linker.downcallHandle(
            check,
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS),
            Linker.Option.firstVariadicArg(3),
        )
        return Arena.ofConfined().use { arena ->
            val pid = ProcessHandle.current().pid().toInt()
            handle.invokeWithArguments(pid, arena.allocateFrom("mach-lookup"), SANDBOX_FILTER_GLOBAL_NAME, arena.allocateFrom(service)) as Int != 0
        }
    }

    private companion object {
        /** The Mach service of `aned`, the Neural Engine daemon Vision's text recogniser runs on. */
        const val NEURAL_ENGINE_SERVICE = "com.apple.appleneuralengine"

        /**
         * `SANDBOX_FILTER_GLOBAL_NAME` of libsandbox's `enum sandbox_filter_type` (NONE, PATH,
         * GLOBAL_NAME, ...). ⚠ `sandbox_check` is private SPI, absent from the SDK's `sandbox.h`, so
         * the value is spelled here: with it, a profile denying the service answers 1 for that name
         * and 0 for an allowed one.
         */
        const val SANDBOX_FILTER_GLOBAL_NAME = 2
    }

    /** The extraction as text, or a failure that names the reader's reason rather than only its type. */
    private fun assertRead(extraction: TextExtraction): TextExtraction.Text = assertIs<TextExtraction.Text>(extraction, "the reader answered $extraction")

    @Test
    fun aScannedPdf_isReadByVision_intoLinesTheAmountRulesRead() {
        if (!VisionPageOcr.isAvailable) return
        assumeNoSandboxDeniesVision()
        val bytes = scannedReceipt()
        // The premise: PDFBox alone finds nothing in it.
        assertTrue(Loader.loadPDF(bytes).use { org.apache.pdfbox.text.PDFTextStripper().getText(it) }.isBlank())

        val read = assertRead(PdfBoxTextExtractor(ocr = VisionPageOcr).extract(bytes, cutShort = false))
        assertEquals(TextKind.OCR, read.kind)
        assertTrue("RECHNUNG" in read.text, read.text)
        // The price stands in a column: one line, set off by the gap the amount rules read as one.
        assertTrue(Regex("""Gesamtbetrag {2,}45,90 EUR""").containsMatchIn(read.text), read.text)
        assertTrue(read.text.indexOf("RECHNUNG") < read.text.indexOf("Gesamtbetrag"), read.text)
    }

    /**
     * A photographed receipt (CS-5b, §19): a phone's photo of a till slip, a few degrees askew, read
     * by Vision into lines in which the amount rules find the total.
     */
    @Test
    fun aPhotographedReceipt_isReadByVision_andItsTotalFound() {
        if (!VisionPageOcr.isAvailable) return
        assumeNoSandboxDeniesVision()
        val photo = BufferedImage(1500, 2000, BufferedImage.TYPE_INT_RGB)
        photo.createGraphics().apply {
            color = Color(120, 110, 100)
            fillRect(0, 0, photo.width, photo.height)
            rotate(Math.toRadians(2.0), 750.0, 1000.0)
            color = Color(245, 243, 236)
            fillRect(300, 200, 900, 1500)
            color = Color(30, 30, 30)
            font = Font(Font.MONOSPACED, Font.PLAIN, 34)
            drawString("CAFE AM MARKT", 450, 320)
            drawString("Cappuccino", 340, 520)
            drawString("3,80", 1020, 520)
            drawString("Croissant", 340, 580)
            drawString("2,40", 1020, 580)
            drawString("Wasser", 340, 640)
            drawString("1,90", 1020, 640)
            drawString("SUMME EUR", 340, 760)
            drawString("8,10", 1020, 760)
            dispose()
        }
        val jpeg = ByteArrayOutputStream().also { javax.imageio.ImageIO.write(photo, "jpg", it) }.toByteArray()

        val read = assertRead(ImageOcrTextExtractor(VisionPageOcr).extract(jpeg, cutShort = false))
        assertEquals(TextKind.OCR, read.kind)
        assertTrue(read.mentionsNeedATotal)
        val total = org.tenshu.inference.proxy.AmountRules.find(read.text).singleOrNull { it.role == org.tenshu.inference.AmountMention.Roles.TOTAL }
        assertEquals(810L, total?.minor, read.text)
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
            val layout = "+layout${org.tenshu.file.proxy.OcrLayout.VERSION}"
            val vision = "pdfOcr-vision${app.tenshu.macos.MacTextVision.REVISION}$layout"
            val images = "imageOcr-vision${app.tenshu.macos.MacTextVision.REVISION}$layout"
            val bound = koin.get<List<org.tenshu.file.proxy.TextExtractor>>(org.koin.core.qualifier.named(app.tenshu.control.di.PLATFORM_OCR_TEXT_EXTRACTORS))
            assertEquals(listOf(vision, images), bound.map { it.id })
            // ⚠⚠ The set the walk uses: the OCR reader must come first, or the plain one claims every PDF.
            val set = assertNotNull(koin.get<OcrSet>().extractors)
            assertEquals(vision, set.forName("Scan.PDF")?.id)
            assertEquals("plainText", set.forName("notes.txt")?.id)
            assertEquals(images, set.forName("IMG_0042.HEIC")?.id)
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
