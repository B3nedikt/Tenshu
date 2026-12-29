package app.tenshu.mail

import app.tenshu.mail.model.MailReading
import app.tenshu.mail.model.MailReadingBlock
import app.tenshu.mail.model.MailReadingSpan
import org.tenshu.mail.MailBlock
import org.tenshu.mail.MailDocument
import org.tenshu.mail.MailRun
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The body as the iOS shell draws it (`MailReading`, `mail-private-email-service.md` §3.9 *The iOS app*). */
class MailReadingTest {

    @Test
    fun plainTextSplitsAtBlankLinesAndKeepsLinesInsideAParagraph() {
        val blocks = MailReading.fromPlainText("Hi Ana,\nsee below.\n\nThanks\r\nBen")
        assertEquals(listOf("Hi Ana,\nsee below.", "Thanks\nBen"), blocks.map { it.spans.joinToString("") { s -> s.text } })
        assertTrue(blocks.all { it.kind == MailReadingBlock.Kind.PARAGRAPH && it.quoteDepth == 0 })
    }

    @Test
    fun quotedLinesBecomeQuoteDepthWithoutTheirMarks() {
        val blocks = MailReading.fromPlainText("Sure.\n> Can you come?\n>> When?\n> Yes")
        assertEquals(listOf(0 to "Sure.", 1 to "Can you come?", 2 to "When?", 1 to "Yes"), blocks.map { it.quoteDepth to it.spans.single().text })
    }

    @Test
    fun webLinksAreFoundWithoutTheSentencesPunctuation() {
        val spans = MailReading.spans("See https://example.org/a?b=1. Or (http://x.test/).")
        assertEquals(
            listOf(
                MailReadingSpan("See "),
                MailReadingSpan("https://example.org/a?b=1", link = "https://example.org/a?b=1"),
                MailReadingSpan(". Or ("),
                MailReadingSpan("http://x.test/", link = "http://x.test/"),
                MailReadingSpan(")."),
            ),
            spans,
        )
    }

    @Test
    fun onlyWebLinksAreLinks() {
        assertEquals(listOf(MailReadingSpan("mailto:a@b.test javascript:alert(1)")), MailReading.spans("mailto:a@b.test javascript:alert(1)"))
        assertFalse(MailReading.isWebLink("file:///etc/passwd"))
        assertTrue(MailReading.isWebLink(" HTTPS://example.org"))
    }

    @Test
    fun anEmptyBodyIsNoBlocks() {
        assertEquals(emptyList(), MailReading.fromPlainText(""))
        assertEquals(listOf(MailReadingSpan("")), MailReading.spans(""))
    }

    @Test
    fun aDocumentKeepsItsStructureAndNeverALinkThatIsNotAWebOne() {
        val document = MailDocument(
            listOf(
                MailBlock(MailBlock.Kind.HEADING, listOf(MailRun("Title", bold = true)), headingLevel = 2),
                MailBlock(
                    MailBlock.Kind.PARAGRAPH,
                    listOf(MailRun("site", link = "https://example.org"), MailRun("bad", link = "ftp://x"), MailRun("logo", image = true, imageSource = "https://t.test/p.gif")),
                    quoteDepth = 1,
                    listDepth = 1,
                    marker = "•",
                ),
                MailBlock(MailBlock.Kind.RULE, emptyList()),
            ),
        )
        val blocks = MailReading.fromDocument(document)
        assertEquals(listOf(MailReadingBlock.Kind.HEADING, MailReadingBlock.Kind.PARAGRAPH, MailReadingBlock.Kind.RULE), blocks.map { it.kind })
        assertEquals(2, blocks[0].headingLevel)
        assertTrue(blocks[0].spans.single().bold)
        val paragraph = blocks[1]
        assertEquals(1, paragraph.quoteDepth)
        assertEquals("•", paragraph.marker)
        assertEquals("https://example.org", paragraph.spans[0].link)
        assertNull(paragraph.spans[1].link)
        // ⚠ An image keeps its text and is marked; where it would load from is not carried at all.
        assertTrue(paragraph.spans[2].image)
        assertEquals("logo", paragraph.spans[2].text)
    }
}
