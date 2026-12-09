package org.tenshu.file.proxy

import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * [AndroidPdfTextExtractor] on the real framework engine (`drive-content-search.md` §20). The PDFs
 * are made here with `PdfDocument`, whose text is real text, as a phone's printed invoice's is.
 *
 * Run: `./gradlew :file-service-proxy:connectedAndroidDeviceTest` with an Android 15+ emulator.
 */
@RunWith(AndroidJUnit4::class)
class AndroidPdfTextExtractorTest {

    @Before
    fun androidFifteen() = assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM)

    /** One page per entry, each line of it drawn as text. */
    private fun pdf(vararg pages: List<String>): ByteArray {
        val document = PdfDocument()
        try {
            pages.forEachIndexed { index, lines ->
                val page = document.startPage(PdfDocument.PageInfo.Builder(595, 842, index + 1).create())
                val paint = Paint().apply { textSize = 12f }
                lines.forEachIndexed { line, text -> page.canvas.drawText(text, 72f, 100f + 20f * line, paint) }
                document.finishPage(page)
            }
            return ByteArrayOutputStream().also(document::writeTo).toByteArray()
        } finally {
            document.close()
        }
    }

    private fun text(extraction: TextExtraction): TextExtraction.Text = assertIs<TextExtraction.Text>(extraction, "$extraction")

    @Test
    fun aPdfsText_isRead_pageByPage_withNewlinesOnly() {
        val read = text(AndroidPdfTextExtractor().extract(pdf(listOf("Invoice 2024-113", "Total due 45.90 EUR"), listOf("Appendix")), cutShort = false))
        assertTrue("Invoice 2024-113" in read.text, read.text)
        assertTrue(Regex("""Total due 45\.90 EUR""").containsMatchIn(read.text), read.text)
        assertTrue(read.text.indexOf("Total due") < read.text.indexOf("Appendix"), read.text)
        assertFalse('\r' in read.text, read.text)
        assertTrue(read.text.lines().any { it.trim() == "Invoice 2024-113" }, "each drawn line its own line: ${read.text}")
        assertFalse(read.truncated)
    }

    @Test
    fun aDocumentPastThePageCap_isReadUpToIt_andSaysSo() {
        val read = text(AndroidPdfTextExtractor(maxPages = 2).extract(pdf(listOf("one"), listOf("two"), listOf("three")), cutShort = false))
        assertTrue("two" in read.text && "three" !in read.text, read.text)
        assertTrue(read.truncated)
    }

    @Test
    fun aDocumentPastTheCharacterCap_isCut_andSaysSo() {
        val read = text(AndroidPdfTextExtractor(maxChars = 5).extract(pdf(listOf("abcdefghij")), cutShort = false))
        assertEquals(5, read.text.length)
        assertTrue(read.truncated)
    }

    @Test
    fun outOfTimeBeforeTheFirstPage_isNotNow_andLaterIsTruncated() {
        var now = 0L
        val starved = AndroidPdfTextExtractor(budgetMillis = 10, nowMillis = { now.also { now += 100 } })
        assertIs<TextExtraction.NotNow>(starved.extract(pdf(listOf("one")), cutShort = false))
        var clock = 0L
        val slow = AndroidPdfTextExtractor(budgetMillis = 150, nowMillis = { clock.also { clock += 100 } })
        val read = text(slow.extract(pdf(listOf("one"), listOf("two"), listOf("three")), cutShort = false))
        assertTrue(read.truncated)
        assertTrue("one" in read.text && "three" !in read.text, read.text)
    }

    @Test
    fun notAPdf_aPdfThatNeedsAPassword_andAFileTooLarge_areFailures() {
        val reader = AndroidPdfTextExtractor()
        assertIs<TextExtraction.Failed>(reader.extract("not a pdf at all".encodeToByteArray(), cutShort = false))
        val locked = reader.extract(java.util.Base64.getDecoder().decode(NEEDS_A_PASSWORD), cutShort = false)
        assertEquals(TextExtraction.Failed("needs a password"), locked)
        assertIs<TextExtraction.Failed>(reader.extract(pdf(listOf("x")), cutShort = true))
    }

    /** ⚠⚠ Decrypted bytes go into memory, never a file the app can leave behind. */
    @Test
    fun nothingIsWrittenToTheAppsFiles() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val before = listOf(context.cacheDir, context.filesDir, context.codeCacheDir).flatMap { it.walkTopDown().map { f -> f.path }.toList() }.toSet()
        AndroidPdfTextExtractor().extract(pdf(listOf("Total 1.00 EUR")), cutShort = false)
        val after = listOf(context.cacheDir, context.filesDir, context.codeCacheDir).flatMap { it.walkTopDown().map { f -> f.path }.toList() }.toSet()
        assertEquals(emptySet(), after - before)
    }

    @Test
    fun itReadsPdfsOnly() {
        val reader = AndroidPdfTextExtractor()
        assertTrue(reader.handles("Invoice.PDF"))
        assertFalse(reader.handles("notes.txt"))
        assertTrue(AndroidPdfTextExtractor.isAvailable)
    }

    private companion object {
        /** A one-page PDF with a user password (PDFBox, RC4-128): what a bank sends a statement as. */
        const val NEEDS_A_PASSWORD = "JVBERi0xLjYKJfbk/N8KMSAwIG9iago8PAovVHlwZSAvQ2F0YWxvZwovVmVyc2lvbiAvMS42Ci9QYWdlcyAyIDAgUgo+PgplbmRvYmoKNCAwIG9iago8PAovTGVuZ3RoIDk3Ci9UeXBlIC9PYmpTdG0KL04gMgovRmlsdGVyIC9GbGF0ZURlY29kZQovRmlyc3QgOQo+PgpzdHJlYW0NCqGyjhqeOEebUWALAsGDVIrlHuDO9LEKaOsZBISrzGGyCPfiiigXpe/jWBDsB4lSMwG7D2T2xl6la5JXMvwXTROfFzEvMZn4iVPGagzOcTXRqAnafDEyFZZB1mPfl3U5IE0NCmVuZHN0cmVhbQplbmRvYmoKNSAwIG9iago8PAovRmlsdGVyIC9TdGFuZGFyZAovViAyCi9SIDMKL0xlbmd0aCAxMjgKL1AgLTQKL08gPDBEQjU4NTVGQzUzMjY1NjlFNzY1OTA2Q0FGNjRFNDQyOUE0QzIwRDZFOTk2RkRFRjk2M0U5QjUwODBGOUUwODM+Ci9VIDw5ODFEMEUzN0E0NzA3MDRGMEJENjQzQjk5RDBENjEyQTI4QkY0RTVFNEU3NThBNDE2NDAwNEU1NkZGRkEwMTA4Pgo+PgplbmRvYmoKNiAwIG9iago8PAovTGVuZ3RoIDMyCi9Sb290IDEgMCBSCi9JRCBbPERENzA4MDg4NDE3RjkxMDAyNjc2MzFCNjNBNzYyRjkxPiA8REQ3MDgwODg0MTdGOTEwMDI2NzYzMUI2M0E3NjJGOTE+XQovRW5jcnlwdCA1IDAgUgovVHlwZSAvWFJlZgovU2l6ZSA3Ci9JbmRleCBbMCA3XQovVyBbMSAyIDFdCi9GaWx0ZXIgL0ZsYXRlRGVjb2RlCj4+CnN0cmVhbQ0KeJxjYGD4z8jAz8DEwALCjIwMfgyMjCJA/JgBACCmAmcNCmVuZHN0cmVhbQplbmRvYmoKc3RhcnR4cmVmCjQ4MwolJUVPRgo="
    }
}
