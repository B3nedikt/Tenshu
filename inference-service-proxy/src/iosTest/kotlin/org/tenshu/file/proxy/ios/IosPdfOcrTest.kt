@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package org.tenshu.file.proxy.ios

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import org.tenshu.file.proxy.OcrPiece
import org.tenshu.file.proxy.TextExtraction
import org.tenshu.file.proxy.TextKind
import platform.CoreGraphics.CGBitmapContextCreate
import platform.CoreGraphics.CGColorSpaceCreateDeviceGray
import platform.CoreGraphics.CGColorSpaceRelease
import platform.CoreGraphics.CGContextDrawImage
import platform.CoreGraphics.CGContextRelease
import platform.CoreGraphics.CGImageAlphaInfo
import platform.CoreGraphics.CGImageGetHeight
import platform.CoreGraphics.CGImageGetWidth
import platform.CoreGraphics.CGImageRef
import platform.CoreGraphics.CGPointMake
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGSizeMake
import platform.Foundation.NSData
import platform.Foundation.NSString
import platform.Foundation.create
import platform.PDFKit.PDFDocument
import platform.UIKit.NSFontAttributeName
import platform.UIKit.UIColor
import platform.UIKit.UIFont
import platform.UIKit.UIGraphicsImageRenderer
import platform.UIKit.UIGraphicsImageRendererFormat
import platform.UIKit.UIGraphicsPDFRenderer
import platform.UIKit.UIRectFill
import platform.UIKit.drawAtPoint
import platform.UIKit.drawInRect
import platform.posix.memcpy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [IosPdfTextExtractor] with an engine (`drive-content-search.md` §23): which pages reach it, what
 * they look like when they do, and what the document's text is after.
 *
 * ⚠⚠ The engine here is a recorder, and it counts each page's INK: the simulator's Vision reads
 * nothing (see `IosImageOcrTest`), so this is what proves a scanned page is drawn at all, rather
 * than handed over white.
 */
class IosPdfOcrTest {

    /** Records each page it is handed, and answers [answer] for it or throws. */
    private class Recording(private val fails: Boolean = false, private val answer: (Int) -> List<OcrPiece> = { emptyList() }) : IosPageOcr {
        override val id = "fake1"
        val sizes = mutableListOf<Pair<Int, Int>>()
        val ink = mutableListOf<Int>()
        /** Each page's ink per quarter, top-left, top-right, bottom-left, bottom-right. */
        val quarters = mutableListOf<List<Int>>()
        override fun read(image: CGImageRef): List<OcrPiece> {
            sizes += CGImageGetWidth(image).toInt() to CGImageGetHeight(image).toInt()
            ink += darkPixels(image)
            quarters += inkByQuarter(image)
            if (fails) throw IllegalStateException("engine down")
            return answer(sizes.size)
        }
    }

    private sealed interface Page
    private data class Typed(val line: String) : Page
    private data class Scanned(val line: String) : Page

    /**
     * A PDF of [pages] at [width] × [height] points: a [Typed] page has a text layer, a [Scanned] one
     * only a picture of its line. Each page then turned by [rotation] degrees.
     */
    private fun pdf(vararg pages: Page, width: Double = 595.0, height: Double = 842.0, rotation: Long = 0): ByteArray {
        val renderer = UIGraphicsPDFRenderer(bounds = CGRectMake(0.0, 0.0, width, height))
        val font = mapOf<Any?, Any?>(NSFontAttributeName to UIFont.systemFontOfSize(28.0))
        var data: NSData = renderer.PDFDataWithActions { context ->
            for (page in pages) {
                context?.beginPage()
                when (page) {
                    is Typed -> NSString.create(string = page.line).drawAtPoint(CGPointMake(40.0, 60.0), withAttributes = font)
                    is Scanned -> picture(page.line).drawInRect(CGRectMake(40.0, 60.0, 500.0, 80.0))
                }
            }
        }
        if (rotation != 0L) {
            val document = PDFDocument(data = data)
            for (index in 0 until document.pageCount.toInt()) document.pageAtIndex(index.toULong())!!.rotation = rotation
            data = document.dataRepresentation()!!
        }
        val out = ByteArray(data.length.toInt())
        out.usePinned { memcpy(it.addressOf(0), data.bytes, data.length) }
        return out
    }

    private fun picture(line: String) = UIGraphicsImageRenderer(
        size = CGSizeMake(500.0, 80.0),
        format = UIGraphicsImageRendererFormat().apply { scale = 1.0; opaque = true },
    ).imageWithActions { _ ->
        UIColor.whiteColor.setFill()
        UIRectFill(CGRectMake(0.0, 0.0, 500.0, 80.0))
        NSString.create(string = line).drawAtPoint(CGPointMake(10.0, 20.0), withAttributes = mapOf<Any?, Any?>(NSFontAttributeName to UIFont.systemFontOfSize(36.0)))
    }

    private fun piece(text: String) = OcrPiece(text, 0.9f, 10.0, 10.0, 200.0, 20.0)

    private fun text(extraction: TextExtraction): TextExtraction.Text = assertIs<TextExtraction.Text>(extraction, "$extraction")

    @Test
    fun theStamp_namesTheEngineAndTheLayout_andThePlainReaderKeepsItsOwn() {
        assertEquals("iosPdfOcr-fake1+layout2", IosPdfTextExtractor(ocr = Recording()).id)
        assertEquals("iosPdfText", IosPdfTextExtractor().id)
    }

    @Test
    fun aScannedPage_isDrawnWithItsInk_atTwoHundredDpi_andReadAsOcr() {
        val engine = Recording { listOf(piece("Total EUR 3.20")) }

        val read = text(IosPdfTextExtractor(ocr = engine).extract(pdf(Scanned("Total EUR 3.20")), cutShort = false))

        assertEquals(listOf(1653 to 2339), engine.sizes, "A4 at 200 dpi")
        assertEquals(0, engine.quarters.single().indexOf(engine.quarters.single().max()), "upright: the line is top left, ${engine.quarters}")
        assertTrue(engine.ink.single() > 500, "the page reached the engine with its text drawn: ${engine.ink}")
        assertEquals("Total EUR 3.20", read.text.trim())
        assertEquals(TextKind.OCR, read.kind)
        assertNull(read.mentionText, "a scan with no text layer has its amounts from OCR")
    }

    @Test
    fun aTypedPage_neverReachesTheEngine() {
        val engine = Recording { listOf(piece("never")) }
        val read = text(IosPdfTextExtractor(ocr = engine).extract(pdf(Typed("Invoice 2024")), cutShort = false))
        assertEquals(0, engine.sizes.size)
        assertTrue("Invoice 2024" in read.text, read.text)
        assertNull(read.kind)
    }

    @Test
    fun aMixedDocument_isOcr_withItsAmountsFromTheTextLayerAlone() {
        val engine = Recording { listOf(piece("Scanned total 9.99")) }

        val read = text(IosPdfTextExtractor(ocr = engine).extract(pdf(Typed("Invoice total 45.90"), Scanned("x")), cutShort = false))

        assertEquals(1, engine.sizes.size)
        assertTrue("Invoice total 45.90" in read.text && "Scanned total 9.99" in read.text, read.text)
        assertEquals(TextKind.OCR, read.kind)
        assertEquals("Invoice total 45.90", read.mentionText?.trim())
    }

    @Test
    fun aPageTurnedAQuarter_isReadUpright_withItsSidesSwapped() {
        val engine = Recording()
        IosPdfTextExtractor(ocr = engine).extract(pdf(Scanned("Sideways"), rotation = 90), cutShort = false)
        assertEquals(listOf(2339 to 1653), engine.sizes)
        assertTrue(engine.ink.single() > 500, "turned, not drawn off the page: ${engine.ink}")
        // A quarter turn clockwise, as a viewer shows it, carries the top-left line to the top right.
        assertEquals(1, engine.quarters.single().indexOf(engine.quarters.single().max()), "turned, not mirrored: ${engine.quarters}")
    }

    @Test
    fun aHugePage_isDrawnAtTheEdgeCap() {
        val engine = Recording()
        IosPdfTextExtractor(ocr = engine).extract(pdf(Scanned("Poster"), width = 5000.0, height = 2500.0), cutShort = false)
        assertEquals(listOf(3000 to 1500), engine.sizes)
        assertTrue(engine.ink.single() > 0, "${engine.ink}")
    }

    @Test
    fun anEngineFailure_isNotNow_neverAVerdict() {
        assertIs<TextExtraction.NotNow>(IosPdfTextExtractor(ocr = Recording(fails = true)).extract(pdf(Scanned("x")), cutShort = false))
    }

    @Test
    fun aBlankScan_isTextWithNothing_notOcrText() {
        val read = text(IosPdfTextExtractor(ocr = Recording()).extract(pdf(Scanned("x")), cutShort = false))
        assertEquals("", read.text.trim())
        assertNull(read.kind)
    }

    @Test
    fun withoutAnEngine_aScanIsNoText_andNothingIsDrawn() {
        val read = text(IosPdfTextExtractor().extract(pdf(Scanned("Total")), cutShort = false))
        assertEquals("", read.text.trim())
        assertNull(read.kind)
    }

    @Test
    fun aDocumentPastTheOcrPageCap_isReadUpToIt_andMarked() {
        val engine = Recording { listOf(piece("page $it")) }
        val read = text(IosPdfTextExtractor(ocr = engine, maxOcrPages = 2).extract(pdf(Scanned("a"), Scanned("b"), Scanned("c")), cutShort = false))
        assertEquals(2, engine.sizes.size)
        assertTrue("page 2" in read.text && "page 3" !in read.text, read.text)
        assertTrue(read.truncated)
    }

    @Test
    fun onceAPageIsReadByTheEngine_theLongerBudgetHolds() {
        var now = 0L
        val engine = Recording { listOf(piece("read")) }
        // Each clock read advances 6: the second page's check, at 12, is past the plain budget of 10
        // and inside the OCR budget of 100.
        val reader = IosPdfTextExtractor(ocr = engine, budgetMillis = 10, ocrBudgetMillis = 100, nowMillis = { now.also { now += 6 } })
        val read = text(reader.extract(pdf(Scanned("a"), Scanned("b")), cutShort = false))
        assertEquals(2, engine.sizes.size)
        assertTrue(!read.truncated)
    }

    companion object {
        /** How many of [image]'s pixels are darker than mid-grey. */
        fun darkPixels(image: CGImageRef): Int = inkByQuarter(image).sum()

        /** [darkPixels] per quarter of [image]: top-left, top-right, bottom-left, bottom-right. */
        fun inkByQuarter(image: CGImageRef): List<Int> {
            val width = CGImageGetWidth(image).toInt()
            val height = CGImageGetHeight(image).toInt()
            val pixels = ByteArray(width * height)
            val grey = CGColorSpaceCreateDeviceGray()
            pixels.usePinned { pinned ->
                val context = CGBitmapContextCreate(pinned.addressOf(0), width.toULong(), height.toULong(), 8u, width.toULong(), grey, CGImageAlphaInfo.kCGImageAlphaNone.value)
                CGContextDrawImage(context, CGRectMake(0.0, 0.0, width.toDouble(), height.toDouble()), image)
                CGContextRelease(context)
            }
            CGColorSpaceRelease(grey)
            // ⚠ A bitmap context's first row in memory is the image's top.
            val counts = IntArray(4)
            for (y in 0 until height) for (x in 0 until width) {
                if ((pixels[y * width + x].toInt() and 0xFF) < 128) counts[(if (y < height / 2) 0 else 2) + (if (x < width / 2) 0 else 1)]++
            }
            return counts.toList()
        }
    }
}
