@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class, ExperimentalEncodingApi::class)

package org.tenshu.file.proxy.ios

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import org.tenshu.file.proxy.TextExtraction
import platform.CoreGraphics.CGPointMake
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSData
import platform.Foundation.NSString
import platform.Foundation.create
import platform.UIKit.NSFontAttributeName
import platform.UIKit.UIFont
import platform.UIKit.UIGraphicsPDFRenderer
import platform.UIKit.drawAtPoint
import platform.posix.memcpy
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * [IosPdfTextExtractor] over PDFs UIKit draws here (`drive-content-search.md` §21).
 *
 * ⚠ Here, not in `:file-service-proxy`, which owns the reader: the root build runs no `-proxy`
 * module's iOS tests but this one's.
 */
class IosPdfTextExtractorTest {

    /** A PDF of [pages], each page's lines drawn as text. */
    private fun pdf(vararg pages: List<String>): ByteArray {
        val renderer = UIGraphicsPDFRenderer(bounds = CGRectMake(0.0, 0.0, 595.0, 842.0))
        val data: NSData = renderer.PDFDataWithActions { context ->
            for (lines in pages) {
                context?.beginPage()
                lines.forEachIndexed { row, line ->
                    NSString.create(string = line).drawAtPoint(
                        CGPointMake(40.0, 40.0 + row * 24.0),
                        withAttributes = mapOf<Any?, Any?>(NSFontAttributeName to UIFont.systemFontOfSize(14.0)),
                    )
                }
            }
        }
        val out = ByteArray(data.length.toInt())
        out.usePinned { memcpy(it.addressOf(0), data.bytes, data.length) }
        return out
    }

    private fun text(extraction: TextExtraction): TextExtraction.Text = assertIs<TextExtraction.Text>(extraction, "$extraction")

    @Test
    fun itReadsEachPagesText_inOrder_withNewlinesOnly() {
        val read = text(IosPdfTextExtractor().extract(pdf(listOf("Rechnung 2024", "Summe 45,90 EUR"), listOf("Seite zwei")), cutShort = false))
        assertTrue("Rechnung 2024" in read.text && "Summe 45,90 EUR" in read.text, read.text)
        assertTrue(read.text.indexOf("Summe") < read.text.indexOf("Seite zwei"), read.text)
        assertFalse('\r' in read.text, "only newlines")
        assertFalse(read.truncated)
    }

    @Test
    fun aDocumentPastThePageCap_isReadUpToIt_andMarked() {
        val read = text(IosPdfTextExtractor(maxPages = 1).extract(pdf(listOf("first page"), listOf("second page")), cutShort = false))
        assertTrue("first page" in read.text)
        assertFalse("second page" in read.text)
        assertTrue(read.truncated)
    }

    @Test
    fun aDocumentPastTheCharacterCap_isCut_andMarked() {
        val read = text(IosPdfTextExtractor(maxChars = 8).extract(pdf(listOf("abcdefghijklmnop")), cutShort = false))
        assertEquals(8, read.text.length)
        assertTrue(read.truncated)
    }

    @Test
    fun outOfTimeBeforeTheFirstPage_isNotNow_andLaterOnIsTruncated() {
        var now = 0L
        val starved = IosPdfTextExtractor(budgetMillis = 10, nowMillis = { now.also { now += 100 } })
        assertIs<TextExtraction.NotNow>(starved.extract(pdf(listOf("a page")), cutShort = false))
        var later = 0L
        // The first page is read in time, the second is not.
        val slow = IosPdfTextExtractor(budgetMillis = 10, nowMillis = { later.also { later += 6 } })
        val read = text(slow.extract(pdf(listOf("page one"), listOf("page two")), cutShort = false))
        assertTrue("page one" in read.text && "page two" !in read.text, read.text)
        assertTrue(read.truncated)
    }

    @Test
    fun notAPdf_aPassword_andAFileTooLarge_areFailures() {
        val reader = IosPdfTextExtractor()
        assertIs<TextExtraction.Failed>(reader.extract("not a pdf at all".encodeToByteArray(), cutShort = false))
        assertIs<TextExtraction.Failed>(reader.extract(ByteArray(0), cutShort = false))
        val locked = reader.extract(Base64.decode(NEEDS_A_PASSWORD), cutShort = false)
        assertEquals("needs a password", assertIs<TextExtraction.Failed>(locked).reason)
        assertIs<TextExtraction.Failed>(reader.extract(pdf(listOf("fine")), cutShort = true))
    }

    @Test
    fun itHandlesPdfsOnly() {
        val reader = IosPdfTextExtractor()
        assertTrue(reader.handles("a.pdf") && reader.handles("B.PDF"))
        assertFalse(reader.handles("a.txt") || reader.handles("pdf") || reader.handles("a.pdf.zip"))
    }

    private companion object {
        /** A one-page PDF with a user password (PDFBox, RC4-128), the Android test's fixture. */
        const val NEEDS_A_PASSWORD = "JVBERi0xLjYKJfbk/N8KMSAwIG9iago8PAovVHlwZSAvQ2F0YWxvZwovVmVyc2lvbiAvMS42Ci9QYWdlcyAyIDAgUgo+PgplbmRvYmoKNCAwIG9iago8PAovTGVuZ3RoIDk3Ci9UeXBlIC9PYmpTdG0KL04gMgovRmlsdGVyIC9GbGF0ZURlY29kZQovRmlyc3QgOQo+PgpzdHJlYW0NCqGyjhqeOEebUWALAsGDVIrlHuDO9LEKaOsZBISrzGGyCPfiiigXpe/jWBDsB4lSMwG7D2T2xl6la5JXMvwXTROfFzEvMZn4iVPGagzOcTXRqAnafDEyFZZB1mPfl3U5IE0NCmVuZHN0cmVhbQplbmRvYmoKNSAwIG9iago8PAovRmlsdGVyIC9TdGFuZGFyZAovViAyCi9SIDMKL0xlbmd0aCAxMjgKL1AgLTQKL08gPDBEQjU4NTVGQzUzMjY1NjlFNzY1OTA2Q0FGNjRFNDQyOUE0QzIwRDZFOTk2RkRFRjk2M0U5QjUwODBGOUUwODM+Ci9VIDw5ODFEMEUzN0E0NzA3MDRGMEJENjQzQjk5RDBENjEyQTI4QkY0RTVFNEU3NThBNDE2NDAwNEU1NkZGRkEwMTA4Pgo+PgplbmRvYmoKNiAwIG9iago8PAovTGVuZ3RoIDMyCi9Sb290IDEgMCBSCi9JRCBbPERENzA4MDg4NDE3RjkxMDAyNjc2MzFCNjNBNzYyRjkxPiA8REQ3MDgwODg0MTdGOTEwMDI2NzYzMUI2M0E3NjJGOTE+XQovRW5jcnlwdCA1IDAgUgovVHlwZSAvWFJlZgovU2l6ZSA3Ci9JbmRleCBbMCA3XQovVyBbMSAyIDFdCi9GaWx0ZXIgL0ZsYXRlRGVjb2RlCj4+CnN0cmVhbQ0KeJxjYGD4z8jAz8DEwALCjIwMfgyMjCJA/JgBACCmAmcNCmVuZHN0cmVhbQplbmRvYmoKc3RhcnR4cmVmCjQ4MwolJUVPRgo="
    }
}
