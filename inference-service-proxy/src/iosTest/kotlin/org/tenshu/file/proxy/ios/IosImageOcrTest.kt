@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package org.tenshu.file.proxy.ios

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import org.tenshu.file.proxy.OcrPiece
import org.tenshu.file.proxy.TextExtraction
import org.tenshu.file.proxy.TextKind
import platform.CoreGraphics.CGImageGetHeight
import platform.CoreGraphics.CGImageGetWidth
import platform.CoreGraphics.CGImageRef
import platform.CoreGraphics.CGPointMake
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGSizeMake
import platform.Foundation.NSData
import platform.Foundation.NSDataCompressionAlgorithmZlib
import platform.Foundation.compressedDataUsingAlgorithm
import platform.Foundation.NSString
import platform.Foundation.create
import platform.UIKit.NSFontAttributeName
import platform.UIKit.UIColor
import platform.UIKit.UIFont
import platform.UIKit.UIGraphicsImageRenderer
import platform.UIKit.UIGraphicsImageRendererFormat
import platform.UIKit.UIImageJPEGRepresentation
import platform.UIKit.UIImagePNGRepresentation
import platform.UIKit.UIRectFill
import platform.UIKit.drawAtPoint
import platform.posix.memcpy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [IosImageOcrTextExtractor] over images UIKit draws here (`drive-content-search.md` §23): its bounds
 * and answers, with a recording engine.
 *
 * ⚠⚠ **Not the real Vision.** In the simulator's test runner `VNRecognizeTextRequest` succeeds with
 * no observations on a page that plainly has text, at every level and revision, CPU-only included,
 * so a real-engine test here could only be skipped or fail. The engine is checked by the Mac's
 * `MacTextVision` tests (same revision) and in the app (§23).
 *
 * ⚠ Here, not in `:file-service-proxy`, which owns the reader: the root build runs no `-proxy`
 * module's iOS tests but this one's.
 */
class IosImageOcrTest {

    /** An engine that records the page it was handed and answers [pieces], or throws. */
    private class Recording(private val pieces: List<OcrPiece> = emptyList(), private val fails: Boolean = false) : IosPageOcr {
        override val id = "fake1"
        var pages = 0
        var size: Pair<Int, Int>? = null
        var ink = 0
        override fun read(image: CGImageRef): List<OcrPiece> {
            pages++
            size = CGImageGetWidth(image).toInt() to CGImageGetHeight(image).toInt()
            ink = IosPdfOcrTest.darkPixels(image)
            if (fails) throw IllegalStateException("engine down")
            return pieces
        }
    }

    private fun piece(text: String, top: Double) = OcrPiece(text, 0.9f, 10.0, top, 200.0, 20.0)

    /**
     * A `width × height` image at scale 1 of [lines] in black on white, or on clear when [transparent];
     * PNG unless [jpeg].
     */
    private fun image(width: Int, height: Int, lines: List<String> = emptyList(), transparent: Boolean = false, jpeg: Boolean = false): ByteArray {
        val format = UIGraphicsImageRendererFormat().apply {
            scale = 1.0
            opaque = !transparent
        }
        val renderer = UIGraphicsImageRenderer(size = CGSizeMake(width.toDouble(), height.toDouble()), format = format)
        val image = renderer.imageWithActions { _ ->
            if (!transparent) {
                UIColor.whiteColor.setFill()
                UIRectFill(CGRectMake(0.0, 0.0, width.toDouble(), height.toDouble()))
            }
            lines.forEachIndexed { row, line ->
                NSString.create(string = line).drawAtPoint(
                    CGPointMake(40.0, 40.0 + row * 60.0),
                    withAttributes = mapOf<Any?, Any?>(NSFontAttributeName to UIFont.systemFontOfSize(40.0)),
                )
            }
        }
        val data: NSData = (if (jpeg) UIImageJPEGRepresentation(image, 0.9) else UIImagePNGRepresentation(image))!!
        val out = ByteArray(data.length.toInt())
        out.usePinned { memcpy(it.addressOf(0), data.bytes, data.length) }
        return out
    }

    private fun text(extraction: TextExtraction): TextExtraction.Text = assertIs<TextExtraction.Text>(extraction, "$extraction")

    /** ⚠⚠ Dark text on a transparent PNG is read on white: on black it would be black on black. */
    @Test
    fun aTransparentImage_reachesTheEngineOnWhite_withItsTextDrawn() {
        val engine = Recording()
        IosImageOcrTextExtractor(engine).extract(image(900, 200, listOf("Marmalade notes"), transparent = true), cutShort = false)
        assertTrue(engine.ink in 500 until 900 * 200 / 10, "the text alone is dark: ${engine.ink} of ${900 * 200}")
    }

    @Test
    fun theFormats_areTheDesktops() {
        val reader = IosImageOcrTextExtractor(Recording())
        for (name in listOf("a.jpg", "a.JPEG", "a.png", "a.heic", "a.HEIF")) assertTrue(reader.handles(name), name)
        for (name in listOf("a.gif", "a.pdf", "a.txt", "jpg")) assertTrue(!reader.handles(name), name)
    }

    @Test
    fun theStamp_namesTheEngineAndTheLayout() {
        assertEquals("iosImageOcr-fake1+layout2", IosImageOcrTextExtractor(Recording()).id)
        assertEquals("vision3", VisionTextRecognition.id)
    }

    @Test
    fun aLargeImage_isReadAtTheLongEdgeCap_andASmallOneAtItsOwnSize() {
        val large = Recording()
        IosImageOcrTextExtractor(large).extract(image(4000, 1000), cutShort = false)
        assertEquals(3000 to 750, large.size)

        val small = Recording()
        IosImageOcrTextExtractor(small).extract(image(120, 60, jpeg = true), cutShort = false)
        assertEquals(120 to 60, small.size, "never enlarged")
    }

    @Test
    fun anEngineFailure_isNotNow_neverAVerdict() {
        assertIs<TextExtraction.NotNow>(IosImageOcrTextExtractor(Recording(fails = true)).extract(image(200, 100), cutShort = false))
    }

    @Test
    fun anImageWithNoText_isTextWithNothing_notOcrText() {
        val read = text(IosImageOcrTextExtractor(Recording()).extract(image(200, 100), cutShort = false))
        assertEquals("", read.text)
        assertNull(read.kind)
        assertTrue(!read.mentionsNeedATotal)
    }

    @Test
    fun theEnginesPieces_becomeLines() {
        val read = text(IosImageOcrTextExtractor(Recording(listOf(piece("first", 10.0), piece("second", 60.0)))).extract(image(300, 100), cutShort = false))
        assertEquals("first\nsecond", read.text.trim())
    }

    @Test
    fun aRefusedFile_bytesThatAreNoImage_andAnEmptyFile_areFailures() {
        val engine = Recording()
        val reader = IosImageOcrTextExtractor(engine)
        assertIs<TextExtraction.Failed>(reader.extract(image(200, 100), cutShort = true))
        assertIs<TextExtraction.Failed>(reader.extract("not an image at all".encodeToByteArray(), cutShort = false))
        assertIs<TextExtraction.Failed>(reader.extract(ByteArray(0), cutShort = false))
        assertEquals(0, engine.pages)
    }

    /** ⚠⚠ Refused on its header, before ImageIO decodes a pixel: a hostile header cannot ask for gigabytes. */
    @Test
    fun anImageDeclaringTooManyPixels_isRefusedBeforeItIsDecoded() {
        val engine = Recording()
        val png = pngHeader(width = 8_000, height = 8_000)
        assertTrue(png.size < 1 shl 20, "the file is small: ${png.size} bytes")
        val read = IosImageOcrTextExtractor(engine).extract(png, cutShort = false)
        assertIs<TextExtraction.Failed>(read)
        assertTrue("megapixels" in read.reason, read.reason)
        assertEquals(0, engine.pages)
    }

    /**
     * A complete white PNG of `width × height` at one bit a pixel: a few kilobytes on disk, and
     * `width × height` pixels once decoded. ⚠ Complete, not a bare header: ImageIO reports no size
     * for a large image whose pixel data is missing.
     */
    private fun pngHeader(width: Int, height: Int): ByteArray {
        val signature = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val header = int(width) + int(height) + byteArrayOf(1, 0, 0, 0, 0) // 1-bit grey, no interlace
        val row = ByteArray(1 + (width + 7) / 8) { if (it == 0) 0 else 0xFF.toByte() } // filter none, white
        val raw = ByteArray(row.size * height).also { out -> for (y in 0 until height) row.copyInto(out, y * row.size) }
        return signature + chunk("IHDR", header) + chunk("IDAT", zlib(raw)) + chunk("IEND", ByteArray(0))
    }

    /** [raw] as a zlib stream: Foundation's raw deflate between zlib's header and Adler-32. */
    private fun zlib(raw: ByteArray): ByteArray {
        val deflated = raw.usePinned { NSData.create(bytes = it.addressOf(0), length = raw.size.toULong()) }
            .compressedDataUsingAlgorithm(NSDataCompressionAlgorithmZlib, null)!!
        val body = ByteArray(deflated.length.toInt()).also { out -> out.usePinned { memcpy(it.addressOf(0), deflated.bytes, deflated.length) } }
        var a = 1L
        var b = 0L
        for (byte in raw) {
            a = (a + (byte.toInt() and 0xFF)) % 65521
            b = (b + a) % 65521
        }
        return byteArrayOf(0x78, 0x9C.toByte()) + body + int(((b shl 16) or a).toInt())
    }

    private fun chunk(type: String, body: ByteArray): ByteArray {
        val name = type.encodeToByteArray()
        return int(body.size) + name + body + int(crc32(name + body))
    }

    private fun int(value: Int) = byteArrayOf((value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte())

    private fun crc32(bytes: ByteArray): Int {
        var crc = 0xFFFFFFFF.toInt()
        for (b in bytes) {
            crc = crc xor (b.toInt() and 0xFF)
            repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0xEDB88320.toInt() else crc ushr 1 }
        }
        return crc.inv()
    }
}
