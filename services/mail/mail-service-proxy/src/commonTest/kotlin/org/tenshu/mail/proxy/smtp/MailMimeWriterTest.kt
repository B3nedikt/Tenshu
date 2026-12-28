package org.tenshu.mail.proxy.smtp

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.tenshu.mail.mime.MailMime

/**
 * What [MailMimeWriter] writes reads back, through Mail's own MIME reader, as what was written
 * (`mail-private-email-service.md` §3.11 *Sending from an account*).
 */
class MailMimeWriterTest {

    private fun outgoing(
        subject: String = "Hello",
        text: String = "Hi Bob,\n\nsee you.\n",
        html: String? = null,
        attachments: List<MimeAttachment> = emptyList(),
    ) = MimeOutgoing(
        from = MimeAddress("ann@example.com"),
        to = listOf(MimeAddress("bob@example.org", "Bob Example"), MimeAddress("carol@example.org")),
        cc = listOf(MimeAddress("dan@example.org", "Dän Ümlaut")),
        replyTo = emptyList(),
        subject = subject,
        dateEpochMs = 1_797_614_760_000L,
        messageId = "m-0123abcd@example.com",
        inReplyTo = "question@example.org",
        references = listOf("root@example.org", "question@example.org"),
        text = text,
        html = html,
        attachments = attachments,
    )

    @Test
    fun aPlainMessageReadsBackAsWritten() {
        val bytes = MailMimeWriter.write(outgoing(), Random(1))
        val read = MailMime.read(bytes)

        assertEquals(listOf("ann@example.com"), read.from.map { it.address })
        assertEquals(listOf("bob@example.org", "carol@example.org"), read.to.map { it.address })
        assertEquals("Bob Example", read.to.first().name)
        assertEquals("Dän Ümlaut", read.cc.single().name)
        assertEquals("Hello", read.subject)
        assertEquals("m-0123abcd@example.com", read.messageId)
        assertEquals(listOf("question@example.org"), read.inReplyTo)
        assertEquals(listOf("root@example.org", "question@example.org"), read.references)
        assertEquals(1_797_614_760_000L, read.dateEpochMs)
        assertEquals("Hi Bob,\n\nsee you.", read.textBody?.replace("\r\n", "\n")?.trimEnd())
        assertNull(read.htmlBody)
        assertTrue(read.problems.isEmpty(), "${read.problems}")
        assertTrue(bytes.decodeToString().lines().all { it.length <= 998 })
    }

    @Test
    fun bccIsNeverWritten() {
        val text = MailMimeWriter.write(outgoing()).decodeToString()
        assertFalse(text.contains("Bcc", ignoreCase = true))
    }

    @Test
    fun anythingButAsciiReadsBackUnchanged() {
        val subject = "Grüße aus Köln: 東京 🎉 " + "lang ".repeat(60)
        val body = "Ünïcödé ✓\nzweite Zeile\n"
        val read = MailMime.read(MailMimeWriter.write(outgoing(subject = subject, text = body)))

        assertEquals(subject.trim(), read.subject.trim())
        assertEquals(body.trimEnd(), read.textBody?.replace("\r\n", "\n")?.trimEnd())
    }

    @Test
    fun htmlInlineImagesAndFilesAreEachWhereTheyBelong() {
        val image = ByteArray(300) { it.toByte() }
        val pdf = ByteArray(5_000) { (it * 7).toByte() }
        val read = MailMime.read(
            MailMimeWriter.write(
                outgoing(
                    html = "<p>Look: <img src=\"cid:pic1\"></p>",
                    attachments = listOf(
                        MimeAttachment("bild.png", "image/png", image, contentId = "pic1"),
                        MimeAttachment("Bericht März.pdf", "application/pdf", pdf),
                    ),
                ),
            ),
        )

        assertEquals("<p>Look: <img src=\"cid:pic1\"></p>", read.htmlBody?.trim())
        assertTrue(read.textBody != null)
        val inline = read.attachments.single { it.contentId == "pic1" }
        assertContentEquals(image, inline.bytes)
        val file = read.attachments.single { it.fileName == "Bericht März.pdf" }
        assertEquals("application/pdf", file.mimeType)
        assertContentEquals(pdf, file.bytes)
    }

    @Test
    fun aLeadingDotOrFromSurvivesTheTrip() {
        val body = ".\n.only a dot\nFrom here\n"
        val read = MailMime.read(MailMimeWriter.write(outgoing(text = body)))
        assertEquals(body.trimEnd(), read.textBody?.replace("\r\n", "\n")?.trimEnd())
    }

    @Test
    fun datesAreRfc5322InUtc() {
        assertEquals("Thu, 1 Jan 1970 00:00:00 +0000", MailMimeWriter.rfc5322Date(0))
        assertEquals("Fri, 18 Dec 2026 17:26:00 +0000", MailMimeWriter.rfc5322Date(1_797_614_760_000L))
        assertEquals("Tue, 29 Feb 2028 23:59:59 +0000", MailMimeWriter.rfc5322Date(1_835_481_599_000L))
    }
}
