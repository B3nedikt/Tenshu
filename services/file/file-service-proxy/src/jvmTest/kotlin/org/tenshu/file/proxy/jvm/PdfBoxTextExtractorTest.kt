package org.tenshu.file.proxy.jvm

import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.encryption.AccessPermission
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.tenshu.file.proxy.TextExtraction
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * [PdfBoxTextExtractor] over PDFs this test writes itself, so every case states the document it
 * is about. ⚠ These are PDFBox's own output: text a real-world producer encodes oddly (a missing
 * `ToUnicode` map) is not represented here, and is owed to a run over real documents.
 */
class PdfBoxTextExtractorTest {

    private fun pdf(vararg pages: String, protect: ((PDDocument) -> Unit)? = null): ByteArray =
        PDDocument().use { document ->
            pages.forEach { text ->
                val page = PDPage().also(document::addPage)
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
            protect?.invoke(document)
            ByteArrayOutputStream().also(document::save).toByteArray()
        }

    private fun text(extraction: TextExtraction): TextExtraction.Text = assertIs<TextExtraction.Text>(extraction, "$extraction")

    @Test
    fun theTextOfEveryPageIsExtracted_inPageOrder() {
        val read = text(PdfBoxTextExtractor().extract(pdf("Invoice 2024-113", "Total due: 480 EUR"), cutShort = false))

        assertTrue("Invoice 2024-113" in read.text, read.text)
        assertTrue(read.text.indexOf("Invoice") < read.text.indexOf("Total due"), read.text)
        assertFalse(read.truncated)
    }

    @Test
    fun itClaimsPdfsByName_whateverTheCase_andNothingElse() {
        val extractor = PdfBoxTextExtractor()
        assertTrue(extractor.handles("Report.PDF"))
        assertTrue(extractor.handles("a.b.pdf"))
        assertFalse(extractor.handles("notes.txt"))
        assertFalse(extractor.handles("pdf"))
    }

    /** A scan: pages and no text. A success with nothing in it, so the pass stamps it and moves on. */
    @Test
    fun aPdfWithNoTextLayer_isASuccessWithNoText_notAFailure() {
        val read = text(PdfBoxTextExtractor().extract(pdf("", ""), cutShort = false))

        assertTrue(read.text.isBlank(), "'${read.text}'")
    }

    @Test
    fun bytesThatAreNotAPdf_areAFailure_thatDoesNotQuoteThem() {
        val failed = assertIs<TextExtraction.Failed>(
            PdfBoxTextExtractor().extract("my secret diary, not a pdf at all".encodeToByteArray(), cutShort = false),
        )

        // ⚠ The exact shape, not "does not contain a word": the reason is the exception's CLASS and
        // nothing a parser said, because a parser's message can quote the file.
        assertTrue(Regex("^not a readable PDF: \\w+$").matches(failed.reason), failed.reason)
    }

    /** ⚠⚠ A PDF's cross-reference table is at its END: a prefix is not a shorter document, it is garbage. */
    @Test
    fun aPdfPastTheByteCap_isRefused_neverParsedFromAPrefix() {
        val whole = pdf("Invoice 2024-113")

        assertIs<TextExtraction.Failed>(PdfBoxTextExtractor().extract(whole.copyOf(whole.size / 2), cutShort = true))
        // …and refused on the flag alone, even when the bytes happen to be complete.
        assertIs<TextExtraction.Failed>(PdfBoxTextExtractor().extract(whole, cutShort = true))
    }

    @Test
    fun pagesPastThePageCap_areNotRead_andTheResultSaysSo() {
        val read = text(PdfBoxTextExtractor(maxPages = 2).extract(pdf("first", "second", "third"), cutShort = false))

        assertTrue("second" in read.text && "third" !in read.text, read.text)
        assertTrue(read.truncated)
    }

    @Test
    fun textPastTheCharacterCap_isCutThere_andTheResultSaysSo() {
        val read = text(PdfBoxTextExtractor(maxChars = 10).extract(pdf("abcdefghijklmnopqrstuvwxyz"), cutShort = false))

        assertEquals("abcdefghij", read.text)
        assertTrue(read.truncated)
    }

    @Test
    fun textOfExactlyTheCap_isNotCalledTruncated() {
        val whole = text(PdfBoxTextExtractor().extract(pdf("abcdefghij"), cutShort = false)).text
        val read = text(PdfBoxTextExtractor(maxChars = whole.length).extract(pdf("abcdefghij"), cutShort = false))

        assertEquals(whole, read.text)
        assertFalse(read.truncated)
    }

    /**
     * ⚠⚠ Out of time before the first page is not "a PDF with no text". That answer would be
     * stamped, and the document never read again.
     */
    @Test
    fun outOfTimeBeforeAnyPage_isNotNow_neverAnEmptyDocument() {
        var clock = 0L
        val starved = PdfBoxTextExtractor(budgetMillis = 100, nowMillis = { clock.also { clock += 500 } })

        assertIs<TextExtraction.NotNow>(starved.extract(pdf("first", "second"), cutShort = false))
    }

    /** The budget is checked between pages: what was read before it ran out is kept and marked. */
    @Test
    fun aDocumentThatOutlastsItsTimeBudget_keepsWhatWasRead_andSaysItIsIncomplete() {
        var clock = 0L
        val slow = PdfBoxTextExtractor(budgetMillis = 100, nowMillis = { clock.also { clock += 60 } })

        val read = text(slow.extract(pdf("first", "second", "third", "fourth"), cutShort = false))

        assertTrue("first" in read.text, read.text)
        assertFalse("fourth" in read.text, read.text)
        assertTrue(read.truncated)
    }

    @Test
    fun aPdfThatNeedsAPassword_isRefused() {
        val locked = pdf("the combination is 1234") { document ->
            document.protect(StandardProtectionPolicy("owner", "user", AccessPermission()).apply { encryptionKeyLength = 128 })
        }

        val failed = assertIs<TextExtraction.Failed>(PdfBoxTextExtractor().extract(locked, cutShort = false))
        assertEquals("needs a password", failed.reason)
    }

    /** Encrypted with an owner password only: any reader opens it, and so does this one. */
    @Test
    fun aPdfEncryptedWithAnEmptyUserPassword_isRead() {
        val restricted = pdf("printing is restricted here") { document ->
            document.protect(StandardProtectionPolicy("owner", "", AccessPermission()).apply { encryptionKeyLength = 128 })
        }

        assertTrue("restricted" in text(PdfBoxTextExtractor().extract(restricted, cutShort = false)).text)
    }
}
