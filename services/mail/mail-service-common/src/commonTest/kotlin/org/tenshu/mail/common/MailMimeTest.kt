package org.tenshu.mail.common

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.tenshu.mail.mime.MailExportMarks
import org.tenshu.mail.MailLabel
import org.tenshu.mail.mime.GmailUserLabels
import org.tenshu.mail.mime.MailMime
import org.tenshu.mail.mime.MailMimeAddress
import org.tenshu.mail.mime.MailMimeMessage
import org.tenshu.mail.mime.MailMimeProblem

/**
 * [MailMime] on the shapes real mail takes, and on the ones a hostile sender writes
 * (`docs/proposals/mail-private-email-service.md` §3.2, *Reading internet mail*).
 */
class MailMimeTest {

    private fun read(vararg lines: String): MailMimeMessage = MailMime.read(lines.joinToString("\r\n").encodeToByteArray())

    /** Takeout's labels, quoted where they hold a comma, and Thunderbird's flags. */
    @Test
    fun exportersMarksAreRead() {
        val takeout = MailMime.read(
            ("X-GM-THRID: 1\r\nX-Gmail-Labels: Archived,\"Work, 2024\", =?UTF-8?Q?Ge=C3=B6ffnet?= ,\"say \"\"hi\"\"\", =?UTF-8?Q?a=2Cb?=\r\n" +
                "From: a@x\r\n\r\nx").encodeToByteArray(),
        )
        // A comma inside an encoded word is part of its label.
        assertEquals(listOf("Archived", "Work, 2024", "Geöffnet", "say \"hi\"", "a,b"), takeout.gmailLabels)
        assertEquals("1", takeout.gmailThreadId)
        // Gmail's thread ids are decimal numbers; anything else is no thread id.
        for (id in listOf("1789abc", "", "123456789012345678901")) {
            assertEquals(null, MailMime.read("X-GM-THRID: $id\r\nX-Gmail-Labels: Inbox\r\n\r\nx".encodeToByteArray()).gmailThreadId, id)
        }
        assertEquals("18446744073709551615", MailMime.read("X-GM-THRID: 18446744073709551615\r\nX-Gmail-Labels: Inbox\r\n\r\nx".encodeToByteArray()).gmailThreadId)
        val thunderbird = MailMime.read("X-Mozilla-Status: 000d\r\nX-Mozilla-Status2: 0\r\n\r\nx".encodeToByteArray())
        assertEquals(0x000d, thunderbird.mozillaStatus)
        assertEquals(null, MailMime.read("X-Mozilla-Status: zz\r\n\r\nx".encodeToByteArray()).mozillaStatus)
        val marks = MailExportMarks.of(thunderbird)
        assertTrue(marks.starred && marks.deleted && !marks.sent && !marks.discarded && !marks.inbox)
        // Thunderbird's read flag is not trusted yet: without it a message is still read.
        assertTrue(!marks.unread)
        assertTrue(!MailExportMarks.of(MailMime.read("X-Mozilla-Status: 000c\r\n\r\nx".encodeToByteArray())).unread)
        assertTrue(MailExportMarks.of(takeout).let { !it.unread })
        assertTrue(MailExportMarks.of(MailMime.read("X-GM-THRID: 1\r\nX-Gmail-Labels: Inbox,unread\r\n\r\nx".encodeToByteArray())).unread)
    }

    /** The mailboxes a message was delivered to, read from its headers alone. */
    @Test
    fun deliveredToIsRead() {
        val raw = ("Delivered-To: Ana@Example.org\r\nX-Original-To: <alias@example.org>\r\nDelivered-To: ana@example.org\r\n" +
            "Subject: x\r\n\r\nDelivered-To: body@x.example\r\n").encodeToByteArray()
        assertEquals(listOf("ana@example.org", "alias@example.org"), MailMime.read(raw).deliveredTo)
        assertEquals(listOf("ana@example.org", "alias@example.org"), MailMime.deliveredTo(raw))
        assertEquals(emptyList(), MailMime.deliveredTo("Subject: x\n\nDelivered-To: a@b".encodeToByteArray()))
        assertEquals(setOf("a@b.example", "c@d.example"), org.tenshu.mail.MailOwnAddresses.decode(" A@B.example c@d.example a@b.example nope <x@y> "))
    }

    /**
     * ⚠⚠ An exporter's mark counts only where the exporter writes it, at the top: lower down, or
     * without Takeout's thread id beside it, it is a header the sender wrote.
     */
    @Test
    fun aSendersOwnExportMarksAreIgnored() {
        val forged = listOf(
            "Received: from mx\r\nX-Gmail-Labels: Sent\r\nX-Mozilla-Status: 0008\r\n\r\nx",
            "X-Gmail-Labels: Sent\r\nFrom: a@x\r\n\r\nx",
            "Received: from mx\r\nX-GM-THRID: 1\r\nX-Gmail-Labels: Sent\r\n\r\nx",
            "X-GM-THRID: 1\r\nFrom: a@x\r\n\r\nx",
        )
        for (raw in forged) {
            val message = MailMime.read(raw.encodeToByteArray())
            assertEquals(emptyList(), message.gmailLabels, raw)
            assertEquals(null, message.gmailThreadId, raw)
            assertEquals(null, message.mozillaStatus, raw)
        }
    }

    @Test
    fun aPlainMessageGivesItsHeadersAndBody() {
        val message = read(
            "Return-Path: <ana@example.org>",
            "From: Ana Lima <ana@Example.ORG>",
            "To: bob@example.net, \"Carol C.\" <carol@example.net>",
            "Cc: dave@example.net",
            "Subject: Lunch on",
            " Friday",
            "Date: Thu, 10 Dec 2026 17:53:58 +0100",
            "Message-ID: <abc.123@example.org>",
            "",
            "Hi Bob,",
            "",
            "see you at noon.",
        )
        assertEquals(listOf(MailMimeAddress("ana@example.org", "Ana Lima")), message.from)
        assertEquals(listOf(MailMimeAddress("bob@example.net", ""), MailMimeAddress("carol@example.net", "Carol C.")), message.to)
        assertEquals(listOf(MailMimeAddress("dave@example.net", "")), message.cc)
        assertEquals("Lunch on Friday", message.subject)
        assertEquals(1_796_921_638_000L, message.dateEpochMs)
        assertEquals("abc.123@example.org", message.messageId)
        assertEquals("Hi Bob,\n\nsee you at noon.", message.textBody)
        assertNull(message.htmlBody)
        assertTrue(message.attachments.isEmpty())
        assertTrue(message.problems.isEmpty(), "${message.problems}")
    }

    /** The common newsletter shape: a text and an HTML alternative, the HTML with its images. */
    @Test
    fun alternativesGiveBothBodiesAndRelatedImagesAreInlineAttachments() {
        val message = read(
            "From: news@shop.example",
            "Subject: Sale",
            "MIME-Version: 1.0",
            "Content-Type: multipart/alternative; boundary=\"outer\"",
            "",
            "This is a multi-part message in MIME format.",
            "--outer",
            "Content-Type: text/plain; charset=utf-8",
            "",
            "Plain version.",
            "--outer",
            "Content-Type: multipart/related; boundary=inner",
            "",
            "--inner",
            "Content-Type: text/html; charset=utf-8",
            "",
            "<p>HTML version <img src=\"cid:logo@shop\"></p>",
            "--inner",
            "Content-Type: image/png",
            "Content-Transfer-Encoding: base64",
            "Content-ID: <logo@shop>",
            "",
            "iVBORw0K",
            "--inner--",
            "--outer--",
            "epilogue, ignored",
        )
        assertEquals("Plain version.", message.textBody)
        assertEquals("<p>HTML version <img src=\"cid:logo@shop\"></p>", message.htmlBody)
        val logo = message.attachments.single()
        assertEquals("logo@shop", logo.contentId)
        assertTrue(logo.inline)
        assertEquals("image/png", logo.mimeType)
        assertEquals("attachment-1.png", logo.fileName)
        assertContentEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A), logo.bytes)
        assertTrue(message.problems.isEmpty(), "${message.problems}")
    }

    /** Of two alternatives of one kind, the last is the sender's preferred (RFC 2046). */
    @Test
    fun theLastAlternativeOfAKindWins() {
        val message = read(
            "Content-Type: multipart/alternative; boundary=b",
            "",
            "--b",
            "Content-Type: text/plain",
            "",
            "first",
            "--b",
            "Content-Type: text/plain",
            "",
            "second",
            "--b--",
        )
        assertEquals("second", message.textBody)
    }

    @Test
    fun attachmentsKeepTheirBytesAndTheirNamesInEveryEncoding() {
        val message = read(
            "Content-Type: multipart/mixed; boundary=\"==b==\"",
            "",
            "--==b==",
            "Content-Type: text/plain; charset=us-ascii",
            "",
            "Two files.",
            "--==b==",
            "Content-Type: application/pdf",
            "Content-Disposition: attachment; filename*=UTF-8''%E2%82%AC%20rates.pdf",
            "Content-Transfer-Encoding: base64",
            "",
            "JVBERi0x",
            "LjQK",
            "--==b==",
            "Content-Type: text/plain; name=\"=?UTF-8?Q?Gr=C3=BC=C3=9Fe.txt?=\"",
            "Content-Disposition: attachment",
            "",
            "file text",
            "--==b==",
            "Content-Type: application/octet-stream",
            "Content-Disposition: attachment;",
            " filename*0*=utf-8''long%20name%20;",
            " filename*1=\"in two parts.bin\"",
            "",
            "x",
            "--==b==--",
        )
        assertEquals("Two files.", message.textBody)
        val (pdf, text, long) = message.attachments
        assertEquals("€ rates.pdf", pdf.fileName)
        assertContentEquals("%PDF-1.4\n".encodeToByteArray(), pdf.bytes)
        assertEquals(false, pdf.inline)
        assertEquals("Grüße.txt", text.fileName)
        assertEquals("text/plain", text.mimeType)
        assertContentEquals("file text".encodeToByteArray(), text.bytes)
        assertEquals("long name in two parts.bin", long.fileName)
    }

    @Test
    fun encodedWordsAreDecodedAndJoined() {
        val message = read(
            // One character's bytes split across two words, as senders do.
            "Subject: =?UTF-8?B?R3LD?= =?UTF-8?B?vMOfZSBhdXMgS8O2bG4=?=",
            "From: =?ISO-8859-1?Q?Andr=E9_M=FCller?= <andre@example.de>",
            "To: \"=?utf-8?q?Z=C3=B6e?=\" <zoe@example.de>",
            "",
            "",
        )
        assertEquals("Grüße aus Köln", message.subject)
        assertEquals("André Müller", message.from.single().name)
        assertEquals("Zöe", message.to.single().name)
    }

    @Test
    fun textBodiesAreReadInTheirCharsetAndTransferEncoding() {
        val utf8 = read(
            "Content-Type: text/plain; charset=UTF-8",
            "Content-Transfer-Encoding: quoted-printable",
            "",
            "Caf=C3=A9 au lait, and a line that is long enough to be broken by the encoder=",
            " here.",
        )
        assertEquals("Café au lait, and a line that is long enough to be broken by the encoder here.", utf8.textBody)

        val windows = read(
            "Content-Type: text/plain; charset=iso-8859-1",
            "Content-Transfer-Encoding: quoted-printable",
            "",
            "=93quoted=94 =E9t=E9",
        )
        // Labelled Latin-1, written in Windows-1252, as almost all such mail is.
        assertEquals("“quoted” été", windows.textBody)

        val base64 = read(
            "Content-Type: text/html; charset=\"utf-8\"",
            "Content-Transfer-Encoding: BASE64",
            "",
            "PGI+R3LDvMOfZTwvYj4",
        )
        assertEquals("<b>Grüße</b>", base64.htmlBody)
    }

    /** Header bytes that are not ASCII: UTF-8 when they are valid UTF-8 (RFC 6532), else Windows-1252. */
    @Test
    fun rawHeaderBytesAreReadAsUtf8OrElseWindows1252() {
        val utf8 = MailMime.read("Subject: Grüße\r\n\r\n".encodeToByteArray())
        assertEquals("Grüße", utf8.subject)
        val latin = MailMime.read(byteArrayOf(*"Subject: caf".encodeToByteArray(), 0xE9.toByte(), *"\r\n\r\n".encodeToByteArray()))
        assertEquals("café", latin.subject)
    }

    @Test
    fun addressHeadersReadGroupsCommentsAndQuotedNames() {
        val message = read(
            "To: Team: a@x.org, \"Doe, Jane\" <jane@EXAMPLE.org>;, bob@example.org (Bob B.)",
            "Cc: undisclosed-recipients:;",
            "Reply-To: <noreply@example.org>",
            "Bcc: not an address",
            "",
            "",
        )
        assertEquals(
            listOf(
                MailMimeAddress("a@x.org", ""),
                MailMimeAddress("jane@example.org", "Doe, Jane"),
                MailMimeAddress("bob@example.org", "Bob B."),
            ),
            message.to,
        )
        assertTrue(message.cc.isEmpty())
        assertEquals(listOf(MailMimeAddress("noreply@example.org", "")), message.replyTo)
        assertTrue(message.bcc.isEmpty())
    }

    @Test
    fun threadingAndListHeadersAreKept() {
        val references = (1..150).joinToString(" ") { "<r$it@x>" }
        val message = read(
            "Message-ID: lone-id@example.org",
            "In-Reply-To: <r150@x>",
            "References: $references",
            "List-Unsubscribe: <mailto:leave@list.example>, <https://list.example/u?id=1>",
            "Disposition-Notification-To: Ana <ana@example.org>",
            "",
            "",
        )
        assertEquals("lone-id@example.org", message.messageId)
        assertEquals(listOf("r150@x"), message.inReplyTo)
        assertEquals(MailMime.MAX_IDS, message.references.size)
        assertEquals("r1@x", message.references.first(), "the root is kept: it names the thread")
        assertEquals("r52@x", message.references[1], "and the newest after it")
        assertEquals("r150@x", message.references.last())
        assertEquals(listOf("mailto:leave@list.example", "https://list.example/u?id=1"), message.listUnsubscribe)
        assertEquals("ana@example.org", message.readReceiptTo)
    }

    @Test
    fun datesInTheirOlderFormsAreRead() {
        fun date(value: String) = read("Date: $value", "", "").dateEpochMs
        assertEquals(920_275_200_000L, date("Mon, 1 Mar 99 08:00:00 GMT"))
        assertEquals(1_057_080_600_000L, date("1 Jul 2003 10:30 PDT (Pacific Daylight)"))
        assertEquals(1_796_921_638_000L, date("10 Dec 2026 16:53:58 +0000"))
        assertNull(date("next Tuesday"))
        assertNull(date("31 Foo 2026 10:00:00 +0000"))
    }

    @Test
    fun flowedTextIsJoinedBackIntoItsParagraphs() {
        val message = read(
            "Content-Type: text/plain; charset=utf-8; format=flowed",
            "",
            "This paragraph was wrapped ",
            "by the sender's client.",
            " From a space-stuffed line.",
            "",
            "-- ",
            "Ana",
        )
        assertEquals("This paragraph was wrapped by the sender's client.\nFrom a space-stuffed line.\n\n-- \nAna", message.textBody)
    }

    @Test
    fun flowedText_lineByLine() {
        fun flowed(body: String, deleteSpace: Boolean = false) = MailMime.read(
            "Content-Type: text/plain; format=flowed${if (deleteSpace) "; delsp=yes" else ""}\n\n$body".encodeToByteArray(),
        ).textBody
        assertEquals("\n\n", flowed("\n\n"))
        assertEquals("a b\n", flowed("a \nb\n"))
        assertEquals("ab", flowed("a \nb", deleteSpace = true))
        assertEquals("a ", flowed("a "))
        assertEquals("-- \nb", flowed(" -- \nb"), "a signature line is never joined")

        // The rule, spelled out on lists: every text of these pieces reads the same.
        fun byTheRule(body: String, deleteSpace: Boolean) = body.split('\n').map { it.removePrefix(" ") }.joinToString("") {
            if (it.endsWith(' ') && it != "-- ") (if (deleteSpace) it.dropLast(1) else it) else it + "\n"
        }.removeSuffix("\n")
        val random = Random(7)
        repeat(2_000) {
            val body = "x" + List(random.nextInt(12)) { listOf("\n", " ", "-- ", "a")[random.nextInt(4)] }.joinToString("")
            for (deleteSpace in listOf(false, true)) assertEquals(byTheRule(body, deleteSpace), flowed(body, deleteSpace), "of '$body'")
        }
    }

    /** ⚠⚠ From a stranger, 25 MiB of empty lines: a string for each one would take the process down with it. */
    @Test
    fun aMessageOfEmptyLines_costsNoMoreThanItsSize() {
        val lines = 8 * 1024 * 1024
        val raw = "Content-Type: text/plain; format=flowed\n\n".encodeToByteArray() + ByteArray(lines) { '\n'.code.toByte() }
        assertEquals(lines, MailMime.read(raw).textBody?.length)
    }

    /** ⚠⚠ The mail edge asks for the headers of every stranger's message, one that never ends them included. */
    @Test
    fun readingTheHeaders_readsNoBody() {
        val message = "From: Bob <bob@internet.example>\nSubject: Hi\n"
        val noEnd = (message + "X: ${"y".repeat(60)}\n".repeat(10_000)).encodeToByteArray()
        for (raw in listOf(message, "$message\nbody", "$message\r\nbody").map { it.encodeToByteArray() } + noEnd) {
            val headers = MailMime.readHeaders(raw)
            assertEquals("bob@internet.example", headers.from.single().address)
            assertEquals("Hi", headers.subject)
            assertNull(headers.textBody)
        }
    }

    /** A forwarded message is an attachment, unread: its headers are not this message's. */
    @Test
    fun aForwardedMessageIsAnAttachmentNotABody() {
        val message = read(
            "Subject: Fwd: old",
            "Content-Type: multipart/mixed; boundary=b",
            "",
            "--b",
            "Content-Type: text/plain",
            "",
            "See below.",
            "--b",
            "Content-Type: message/rfc822",
            "",
            "Subject: old",
            "",
            "old body",
            "--b--",
        )
        assertEquals("Fwd: old", message.subject)
        assertEquals("See below.", message.textBody)
        val forwarded = message.attachments.single()
        assertEquals("message/rfc822", forwarded.mimeType)
        assertEquals("attachment-1.eml", forwarded.fileName)
        assertEquals("Subject: old\r\n\r\nold body", forwarded.bytes.decodeToString())
    }

    @Test
    fun aTextPartWithAFileNameOrMarkedAsAnAttachmentIsNotTheBody() {
        val message = read(
            "Content-Type: multipart/mixed; boundary=b",
            "",
            "--b",
            "Content-Type: text/html",
            "Content-Disposition: attachment",
            "",
            "<p>page</p>",
            "--b",
            "Content-Type: text/plain; name=notes.txt",
            "",
            "notes",
            "--b--",
        )
        assertNull(message.textBody)
        assertNull(message.htmlBody)
        assertEquals(listOf("attachment-1.html", "notes.txt"), message.attachments.map { it.fileName })
    }

    // ---- what a hostile sender writes ------------------------------------------------------------

    @Test
    fun aFileNameCannotNameAPathOrHideItself() {
        val message = read(
            "Content-Type: application/octet-stream; name=\"../../etc/passwd\"",
            "",
            "x",
        )
        assertEquals("passwd", message.attachments.single().fileName)
        val hidden = read("Content-Type: application/octet-stream; name=\"..\\\\..\\\\.profile\"", "", "x")
        assertEquals("profile", hidden.attachments.single().fileName)
        val weird = read("Content-Type: Not A Type; name=a.bin", "", "x")
        assertEquals("application/octet-stream", weird.attachments.single().mimeType)
    }

    @Test
    fun aMultipartWithNoClosingBoundaryKeepsItsPartsAndSaysSo() {
        val message = read(
            "Content-Type: multipart/mixed; boundary=b",
            "",
            "--b",
            "Content-Type: text/plain",
            "",
            "the body",
            "--b",
            "Content-Type: application/pdf",
            "",
            "cut off",
        )
        assertEquals("the body", message.textBody)
        assertEquals(1, message.attachments.size)
        assertEquals(setOf(MailMimeProblem.TRUNCATED), message.problems)
    }

    @Test
    fun nestingIsBoundedAndSaysSo() {
        val depth = 50
        val lines = mutableListOf<String>()
        for (level in 0 until depth) {
            lines += "Content-Type: multipart/mixed; boundary=b$level"
            lines += ""
            lines += "--b$level"
        }
        lines += "Content-Type: text/plain"
        lines += ""
        lines += "deep"
        for (level in depth - 1 downTo 0) lines += "--b$level--"
        val message = read(*lines.toTypedArray())
        assertNull(message.textBody, "a part past the depth bound was read")
        assertTrue(MailMimeProblem.TOO_DEEP in message.problems)
    }

    @Test
    fun thePartCountIsBoundedAndSaysSo() {
        val lines = mutableListOf("Content-Type: multipart/mixed; boundary=b", "")
        repeat(MailMime.MAX_PARTS + 50) {
            lines += "--b"
            lines += "Content-Type: application/octet-stream"
            lines += ""
            lines += "x"
        }
        lines += "--b--"
        val message = read(*lines.toTypedArray())
        assertEquals(MailMime.MAX_PARTS - 1, message.attachments.size, "the multipart itself is one of the parts")
        assertTrue(MailMimeProblem.TOO_MANY_PARTS in message.problems)
    }

    /** A quoted-printable `text/plain` body labelled [charset], read; asserts nothing was reported. */
    /** ⚠ The mail edge refuses a message on the count and the device holds it on the reading: they must agree. */
    @Test
    fun attachmentCountIsWhatReadingFinds() {
        val pieces = listOf(
            "--a", "--a--", "--b", "--b--", "--a ", "-- ", "", "", "x", " folded", "\tfolded; name=f", "no colon here", ": empty name", "na me: x",
            "Content-Type: multipart/mixed; boundary=a", "Content-Type: multipart/alternative; boundary=\"b\"", "Content-Type: multipart/mixed",
            "Content-Type: text/html", "content-type: text/plain; name=\"n.txt\"", "Content-Type: text/plain; name=\" \"", "Content-Type: image/png",
            "Content-Type: text/plain; charset=utf-8; format=flowed", "Content-Type:", "Content-Disposition: attachment", "Content-Disposition: inline; filename*=utf-8''%C3%A4",
            "Content-Transfer-Encoding: base64", "Content-Id: <c>", "Subject: s\u00e4", "From a@x Mon", "Content-Type: message/rfc822",
        ).map { it.encodeToByteArray() } + listOf("Content-Type: image/\u0000".encodeToByteArray().also { it[it.size - 1] = 0xFF.toByte() })
        val random = kotlin.random.Random(7)
        var several = 0
        repeat(5_000) {
            var raw = "Content-Type: multipart/mixed; boundary=a\r\n\r\n--a\r\n".encodeToByteArray()
            repeat(random.nextInt(25)) {
                raw += pieces[random.nextInt(pieces.size)] + (if (random.nextBoolean()) "\r\n" else "\n").encodeToByteArray()
            }
            val read = MailMime.read(raw).attachments.size
            if (read > 1) several++
            assertEquals(read, MailMime.attachmentCount(raw), raw.decodeToString())
        }
        assertTrue(several > 100, "the messages made here have attachments: $several")
        val many = "Content-Type: multipart/mixed; boundary=a\r\n\r\n" + "--a\r\nContent-Type: image/png\r\n\r\nx\r\n".repeat(MailMime.MAX_PARTS + 50) + "--a--"
        assertEquals(MailMime.read(many.encodeToByteArray()).attachments.size, MailMime.attachmentCount(many.encodeToByteArray()))
    }

    private fun body(charset: String, quoted: String): String? {
        val message = read("Content-Type: text/plain; charset=$charset", "Content-Transfer-Encoding: quoted-printable", "", quoted)
        assertEquals(emptySet(), message.problems, charset)
        return message.textBody
    }

    /** Every single-byte charset, the bytes written by an encoder other than this reader's tables. */
    @Test
    fun singleByteCharsetsAreRead() {
        val cases = listOf(
            Triple("windows-1250", "P=F8=EDli=9A =9Elu=9Dou=E8k=FD k=F9=F2", "Příliš žluťoučký kůň"),
            Triple("Windows-1251", "=D1=FA=E5=F8=FC =E6=E5 =E5=F9=B8 =FD=F2=E8=F5", "Съешь же ещё этих"),
            Triple("cp1253", "=C5=EB=EB=E7=ED=E9=EA=DC", "Ελληνικά"),
            // ISO-8859-9 is Windows-1254, as ISO-8859-1 is Windows-1252.
            Triple("iso-8859-9", "T=FCrk=E7e =FD=F0=FC=FE=F6=E7", "Türkçe ığüşöç"),
            Triple("windows-1255", "=F9=EC=E5=ED", "שלום"),
            Triple("windows-1256", "=E3=D1=CD=C8=C7", "مرحبا"),
            Triple("windows-1257", "=C0=E8=E6=EB=E1=F0=F8=FB=FE", "Ąčęėįšųūž"),
            // Windows-1258 writes Vietnamese with combining marks, and they are read as such.
            Triple("windows-1258", "Vi=EA=F2t", "Vi\u00EA\u0323t"),
            Triple("tis-620", "=CA=C7=D1=CA=B4=D5", "สวัสดี"),
            Triple("ISO-8859-2", "Za=BF=F3=B3=E6 g=EA=B6l=B1 ja=BC=F1", "Zażółć gęślą jaźń"),
            Triple("iso-8859-3", "=A1a=F5ar", "Ħaġar"),
            Triple("iso-8859-4", "=A6audis", "Ļaudis"),
            Triple("iso-8859-5", "=BF=E0=D8=D2=D5=E2", "Привет"),
            Triple("iso-8859-6", "=E5=D1=CD=C8=C7", "مرحبا"),
            Triple("ISO_8859-7", "=CA=E1=EB=E7=EC=DD=F1=E1", "Καλημέρα"),
            Triple("iso-8859-8", "=F9=EC=E5=ED", "שלום"),
            Triple("iso-8859-8-i", "=F9=EC=E5=ED", "שלום"),
            Triple("iso-8859-10", "=AF=BB", "Ŋŧ"),
            Triple("iso-8859-13", "=C0=FEuolas", "Ąžuolas"),
            Triple("iso-8859-14", "=D0=FE", "Ŵŷ"),
            Triple("iso-8859-15", "=A4 =BCuvre", "€ Œuvre"),
            Triple("iso-8859-16", "=AAtiin=FE=E3", "Știință"),
            Triple("KOI8-R", "=F0=D2=C9=D7=C5=D4, =CD=C9=D2", "Привет, мир"),
            Triple("koi8-u", "=BD=C1=CE=CF=CB =A7=D6=C1=CB", "Ґанок їжак"),
            Triple("IBM866", "=8F=E0=A8=A2=A5=E2, =AC=A8=E0", "Привет, мир"),
            Triple("macintosh", "Cr=8Fme br=9El=8Ee, =DB5", "Crème brûlée, €5"),
            Triple("x-mac-cyrillic", "=A2=E0=ED=EE=EA =BB=E6=E0=EA", "Ґанок їжак"),
        )
        for ((charset, quoted, text) in cases) assertEquals(text, body(charset, quoted), charset)
    }

    /** The labels mail programs write, which are not always the registered ones. */
    @Test
    fun charsetLabelsAreMatchedLoosely() {
        for (label in listOf("WIN-1251", "cp-1251", "\"windows1251\"", "x-cp1251", "Windows_1251")) {
            assertEquals("Привет", body(label, "=CF=F0=E8=E2=E5=F2"), label)
        }
        for (label in listOf("latin2", "ISO8859_2", "iso88592", "iso_8859-2:1987", "l2")) {
            assertEquals("Łódź", body(label, "=A3=F3d=BC"), label)
        }
        assertEquals("Привет", body("koi8r", "=F0=D2=C9=D7=C5=D4"))
        for (label in listOf("cp866", "866", "csIBM866", "ibm-866")) {
            assertEquals("Привет", body(label, "=8F=E0=A8=A2=A5=E2"), label)
        }
        for (label in listOf("mac", "x-mac-roman", "csMacintosh", "MacRoman", "cp10000")) {
            assertEquals("Crème", body(label, "Cr=8Fme"), label)
        }
        for (label in listOf("x-mac-ukrainian", "x-MacCyrillic", "cp10007")) {
            assertEquals("Ґанок", body(label, "=A2=E0=ED=EE=EA"), label)
        }
    }

    /** A byte the charset has no character for is U+FFFD, and the rest of the text still reads. */
    @Test
    fun aByteWithNoCharacterIsTheReplacementCharacter() {
        assertEquals("a\uFFFDb", body("iso-8859-3", "a=A5b"))
        assertEquals("\uFFFDΑ", body("windows-1253", "=AA=C1"))
    }

    /** WHATWG gives IBM866, macintosh and x-mac-cyrillic a character for every byte, so none is U+FFFD. */
    @Test
    fun theDosAndMacCharsetsHaveACharacterForEveryByte() {
        val everyHighByte = (0x80..0xFF).joinToString("") { "=" + it.toString(16).uppercase() }
        for (charset in listOf("IBM866", "macintosh", "x-mac-cyrillic")) {
            val text = body(charset, everyHighByte).orEmpty()
            assertEquals(128, text.length, charset)
            assertTrue('\uFFFD' !in text, charset)
        }
        assertEquals("\uF8FF\u20AC", body("macintosh", "=F0=DB"))
        // WHATWG's x-mac-cyrillic, not the older table a JVM's x-MacCyrillic has: ¢ ∂ ¤ there.
        assertEquals("Ґґ\u20AC", body("x-mac-cyrillic", "=A2=B6=FF"))
        assertEquals("Ё№\u00A0x", body("IBM866", "=F0=FC=FFx"))
    }

    /** Single-byte charsets in an encoded word and in an RFC 2231 file name. */
    @Test
    fun headersAndFileNamesAreReadInSingleByteCharsets() {
        val message = read(
            "Subject: =?KOI8-R?B?8NLJ18XU?= =?windows-1250?Q?=9Elu=9Dou=E8k=FD?=",
            "From: =?iso-8859-7?Q?=CA=E1=EB=E7?= <k@example.gr>",
            "Content-Type: multipart/mixed; boundary=b",
            "",
            "--b",
            "Content-Type: text/plain",
            "",
            "x",
            "--b",
            "Content-Type: application/octet-stream",
            "Content-Disposition: attachment; filename*=windows-1251''%CE%F2%F7%E5%F2.txt",
            "",
            "y",
            "--b--",
        )
        assertEquals("Приветžluťoučký", message.subject)
        assertEquals("Καλη", message.from.single().name)
        assertEquals("Отчет.txt", message.attachments.single().fileName)
        assertEquals(emptySet(), message.problems)
    }

    /** IBM866, macintosh and x-mac-cyrillic in encoded words and in an RFC 2231 file name. */
    @Test
    fun headersAndFileNamesAreReadInTheDosAndMacCharsets() {
        val message = read(
            "Subject: =?IBM866?B?j+CooqXi?= =?macintosh?Q?Cr=8Fme?=",
            "From: =?x-mac-cyrillic?Q?=A2=E0=ED=EE=EA?= <g@example.ua>",
            "Content-Type: multipart/mixed; boundary=b",
            "",
            "--b",
            "Content-Type: text/plain",
            "",
            "x",
            "--b",
            "Content-Type: application/octet-stream",
            "Content-Disposition: attachment; filename*=x-mac-cyrillic''%8E%F2%F7%E5%F2.txt",
            "",
            "y",
            "--b--",
        )
        assertEquals("ПриветCrème", message.subject)
        assertEquals("Ґанок", message.from.single().name)
        assertEquals("Отчет.txt", message.attachments.single().fileName)
        assertEquals(emptySet(), message.problems)
    }

    /** A base64 `text/plain` body labelled [charset], read; asserts nothing was reported. */
    private fun body64(charset: String, base64: String): String? {
        val message = read("Content-Type: text/plain; charset=$charset", "Content-Transfer-Encoding: base64", "", base64)
        assertEquals(emptySet(), message.problems, charset)
        return message.textBody
    }

    /** Each East Asian charset, the bytes written by an encoder other than this reader's tables. */
    @Test
    fun eastAsianCharsetsAreRead() {
        val cases = listOf(
            // Half-width katakana are single bytes in Shift_JIS and two in EUC-JP.
            Triple("Shift_JIS", "k/qWe4zqgsyDgYFbg4uBQbbAtsWBQYq/jprqpA==", "日本語のメール、ｶﾀｶﾅ、漢字熙"),
            // Microsoft's NEC row and full-width forms, which Windows mail is written in.
            Triple("windows-31j", "h0CCbYJkgmKBYA==", "①ＮＥＣ～"),
            Triple("EUC-JP", "xvzL3LjspM6l4aG8peuhoo62jsCOto7FoaK0wbv69KY=", "日本語のメール、ｶﾀｶﾅ、漢字熙"),
            // Three bytes: JIS X 0212, behind 0x8F.
            Triple("EUC-JP", "j7Chj+y/", "丂鷗"),
            Triple("ISO-2022-JP", "GyRCRnxLXDhsJE4lYSE8JWsbKEI=", "日本語のメール"),
            Triple("GB2312", "1tDOxNPKvP4=", "中文邮件"),
            Triple("GBK", "1tDOxOBdvP4=", "中文郵件"),
            // gb18030's four-byte form, here outside the Basic Multilingual Plane.
            Triple("gb18030", "ouPW0JUygjY=", "\u20AC中\uD840\uDC00"),
            Triple("Big5", "pKSk5bZspfM=", "中文郵件"),
            Triple("ks_c_5601-1987", "x9Gxub7uILjewM8=", "한국어 메일"),
            // Unified Hangul Code, outside KS X 1001: Windows writes it under the EUC-KR label.
            Triple("EUC-KR", "jGO55rCix88=", "똠방각하"),
        )
        for ((charset, base64, text) in cases) assertEquals(text, body64(charset, base64), charset)
    }

    /** The labels mail programs write for East Asian charsets. */
    @Test
    fun eastAsianLabelsAreMatchedLoosely() {
        for (label in listOf("sjis", "x-sjis", "MS932", "cp932", "Shift-JIS")) {
            assertEquals("日本語のメール、ｶﾀｶﾅ", body64(label, "k/qWe4zqgsyDgYFbg4uBQbbAtsU="), label)
        }
        for (label in listOf("gb_2312-80", "cp936", "x-gbk", "EUC-CN", "chinese")) {
            assertEquals("中文邮件", body64(label, "1tDOxNPKvP4="), label)
        }
        for (label in listOf("big5-hkscs", "cp950", "x-x-big5")) assertEquals("中文郵件", body64(label, "pKSk5bZspfM="), label)
        for (label in listOf("cp949", "ks_c_5601", "windows-949", "korean")) {
            assertEquals("한국어 메일", body64(label, "x9Gxub7uILjewM8="), label)
        }
    }

    /**
     * Bytes that are not a character are U+FFFD, each once, and an ASCII byte that cut a
     * character short is still read.
     */
    @Test
    fun brokenEastAsianBytesAreTheReplacementCharacter() {
        // A Shift_JIS lead byte, then ASCII; and a lead byte at the very end.
        assertEquals("\uFFFDA\uFFFD", body("Shift_JIS", "=82A=82"))
        // The same in EUC-JP, and a lead byte at the very end in Big5 and EUC-KR: each is one
        // U+FFFD, never a dropped byte.
        assertEquals("\uFFFDA\uFFFD", body("EUC-JP", "=A4A=A4"))
        assertEquals("x\uFFFD", body("Big5", "x=A4"))
        assertEquals("x\uFFFD", body("EUC-KR", "x=B0"))
        // Windows' user-defined Shift_JIS characters are kept, in the Private Use Area.
        assertEquals("\uE000", body("Shift_JIS", "=F0=40"))
        // An EUC-KR lead byte then a byte no trail can be: one character, not two.
        assertEquals("\uFFFD", body("EUC-KR", "=B0=FF"))
        // Big5's four pointers that are a letter and a combining mark.
        assertEquals("\u00CA\u0304\u00EA\u030C", body("Big5", "=88b=88=A5"))
        // gb18030: 0x80 is the euro sign; a four-byte form cut short gives back its bytes; the
        // one pointer the ranges do not compute.
        assertEquals("\u20AC", body("gb18030", "=80"))
        assertEquals("\uFFFD0\uFFFD", body("gb18030", "=810=81=FF"))
        assertEquals("\uE7C7", body("gb18030", "=815=F47"))
        // ISO-2022-JP: an escape that names nothing, and a character cut short at the end.
        assertEquals("\uFFFD(Z", body("ISO-2022-JP", "=1B(Z"))
        assertEquals("\uFFFD", body("ISO-2022-JP", "=1B\$BF"))
        assertEquals("\u00A5~\u203E", body("ISO-2022-JP", "=1B(J\\=1B(B~=1B(J~"))
    }

    /**
     * ISO-2022-JP subjects are split into encoded words that each end in ASCII; joined, one
     * escape follows another with no text between, and that is not an error.
     */
    @Test
    fun eastAsianHeadersAndFileNamesAreRead() {
        val message = read(
            "Subject: =?ISO-2022-JP?B?GyRCN29MPiROGyhC?=",
            " =?ISO-2022-JP?B?GyRCJUYlOSVIGyhC?=",
            "From: =?Big5?B?pXilXw==?= <tp@example.tw>, =?GBK?B?xOO6ww==?= <bj@example.cn>",
            "Content-Type: multipart/mixed; boundary=b",
            "",
            "--b",
            "Content-Type: text/plain",
            "",
            "x",
            "--b",
            "Content-Type: application/pdf",
            "Content-Disposition: attachment; filename*=shift_jis''%95%F1%8D%90%8F%91%2E%70%64%66",
            "",
            "y",
            "--b--",
        )
        assertEquals("件名のテスト", message.subject)
        assertEquals(listOf("台北", "你好"), message.from.map { it.name })
        assertEquals("報告書.pdf", message.attachments.single().fileName)
        assertEquals(emptySet(), message.problems)
    }

    /**
     * Bytes that make a decoder read some of them again (lead bytes, four-byte forms and escapes
     * cut short) still give text no longer than a few characters a byte.
     */
    @Test
    fun brokenEastAsianBytesDoNotStallTheReader() {
        // Lead bytes and partial four-byte forms, which make a decoder read bytes again.
        val hostile = "=81=30=81".repeat(100_000)
        for (charset in listOf("gb18030", "Shift_JIS", "EUC-JP", "Big5", "EUC-KR", "ISO-2022-JP")) {
            val text = body(charset, hostile).orEmpty()
            assertTrue(text.length in 100_000..400_000, "$charset: ${text.length}")
        }
        val escapes = body("ISO-2022-JP", "=1B\$=1B".repeat(100_000)).orEmpty()
        assertTrue(escapes.length <= 300_000, "ISO-2022-JP: ${escapes.length}")
    }

    @Test
    fun anUnknownCharsetIsReadAsUtf8AndSaidSo() {
        val message = read("Content-Type: text/plain; charset=x-klingon", "", "plain enough")
        assertEquals("plain enough", message.textBody)
        assertEquals(setOf(MailMimeProblem.UNKNOWN_CHARSET), message.problems)
    }

    @Test
    fun aHeaderSectionThatNeverEndsIsCutAtItsBound() {
        val big = "X-Filler: " + "a".repeat(1_000)
        val lines = Array(400) { big }
        val message = read(*lines)
        assertTrue(MailMimeProblem.TRUNCATED in message.problems)
    }

    @Test
    fun garbageIsReadWithoutThrowing() {
        for (input in listOf(ByteArray(0), byteArrayOf(0, -1, 13, 10, 13, 10), ":\r\n\r\n".encodeToByteArray(), "Content-Type: multipart/mixed; boundary=\r\n\r\n--\r\n".encodeToByteArray())) {
            MailMime.read(input)
        }
        val lonely = MailMime.read("Content-Type: multipart/mixed\r\n\r\nno boundary".encodeToByteArray())
        assertEquals("multipart/mixed", lonely.attachments.single().mimeType)
    }

    /** Apple Mail marks every attachment `inline`: only a part with a `Content-ID` is shown in the body. */
    @Test
    fun onlyAPartACidCanNameIsInline() {
        val message = read(
            "Content-Type: multipart/mixed; boundary=b",
            "",
            "--b",
            "Content-Type: application/pdf",
            "Content-Disposition: inline; filename=\"report.pdf\"",
            "",
            "x",
            "--b",
            "Content-Type: image/png",
            "Content-ID: <i@x>",
            "Content-Disposition: attachment; filename=photo.png",
            "",
            "y",
            "--b--",
        )
        assertEquals(listOf(false, false), message.attachments.map { it.inline })
    }

    @Test
    fun aFileNameIsShownAsItIsAndStorableEverywhere() {
        fun name(value: String) = read("Content-Type: application/octet-stream; name=\"$value\"", "", "x").attachments.single().fileName
        // A right-to-left override would show this `.exe` as `invoiceexe.pdf`.
        assertEquals("invoiceexe.pdf", name("invoice\u202Eexe.pdf"))
        assertEquals("ab.txt", name("a\u200Bb.txt"))
        assertEquals("a_b_.txt", name("a:b?.txt"))
        assertEquals("_CON.txt", name("CON.txt"))
        assertEquals("x", name(". x ."))
        val long = name("日".repeat(200) + ".txt")
        assertTrue(long.encodeToByteArray().size <= 255, "${long.encodeToByteArray().size} bytes")
        val emoji = name("😀".repeat(100))
        assertEquals(63, emoji.length / 2, "four-byte characters are kept whole")
    }

    @Test
    fun anMboxSeparatorLineIsNotTheStartOfTheBody() {
        val message = read("From ana@example.org Thu Dec 10 17:53:58 2026", "Subject: exported", "", "body")
        assertEquals("exported", message.subject)
        assertEquals("body", message.textBody)
    }

    @Test
    fun lfOnlyLineEndsReadTheSame() {
        val message = MailMime.read(
            listOf(
                "Subject: lf",
                "Content-Type: multipart/mixed; boundary=b",
                "",
                "--b",
                "Content-Type: text/plain",
                "",
                "text",
                "--b--",
            ).joinToString("\n").encodeToByteArray(),
        )
        assertEquals("lf", message.subject)
        assertEquals("text", message.textBody)
        assertTrue(message.problems.isEmpty(), "${message.problems}")
    }

    @Test
    fun anUnclosedAngleBracketGivesNobodyToWriteTo() {
        val message = read("To: <a@x.com, b@y.com", "", "")
        assertTrue(message.to.isEmpty(), "${message.to}")
    }

    /** `--b--x` is not the close of `b`; RFC 2046 forbids it, but it must not end the outer part. */
    @Test
    fun aLineThatOnlyStartsLikeTheCloseDoesNotClose() {
        val message = read(
            "Content-Type: multipart/mixed; boundary=b",
            "",
            "--b",
            "Content-Type: text/plain",
            "",
            "--b--x is text",
            "--b",
            "Content-Type: application/pdf",
            "",
            "pdf",
            "--b--",
        )
        assertEquals("--b--x is text", message.textBody)
        assertEquals(1, message.attachments.size)
    }

    @Test
    fun separatelyPaddedBase64ChunksAreAllRead() {
        val message = read("Content-Type: application/octet-stream", "Content-Transfer-Encoding: base64", "", "YQ==Yg==", "Yw==")
        assertEquals("abc", message.attachments.single().bytes.decodeToString())
    }

    /** One header line with no break is bounded too, not only many lines. */
    @Test
    fun oneHeaderLineLongerThanTheBoundIsCut() {
        val message = read("Subject: " + "=?utf-8?b?YWJj?= ".repeat(200_000), "", "body")
        assertTrue(MailMimeProblem.TRUNCATED in message.problems)
        assertEquals("", message.subject)
    }

    /** A body of nothing but delimiters stops at the part bound instead of holding a part per line. */
    @Test
    fun aBodyOfOnlyDelimitersStopsAtThePartBound() {
        val raw = "Content-Type: multipart/alternative; boundary=b\n\n" + "--b\n".repeat(2_000_000)
        val message = MailMime.read(raw.encodeToByteArray())
        assertTrue(MailMimeProblem.TOO_MANY_PARTS in message.problems)
    }

    /** Thousands of adjacent encoded words are joined in one buffer, not copied once per word. */
    @Test
    fun manyAdjacentEncodedWordsAreJoined() {
        val words = 15_000
        val message = read(
            "Content-Type: application/octet-stream; name=\"" + "=?utf-8?b?YWJj?= ".repeat(words) + "\"",
            "",
            "x",
        )
        assertEquals("abc".repeat(words).take(255), message.attachments.single().fileName)
    }

    /**
     * ⚠ Work is linear in the input at each level: a body full of lines that look like boundaries,
     * nested to the bound, is read in a bounded number of passes, not one pass per line.
     */
    @Test
    fun manyBoundaryLikeLinesAtEveryLevelAreReadInBoundedPasses() {
        val lines = mutableListOf<String>()
        for (level in 0 until MailMime.MAX_DEPTH) {
            lines += "Content-Type: multipart/mixed; boundary=level$level"
            lines += ""
            lines += "--level$level"
        }
        lines += "Content-Type: text/plain"
        lines += ""
        repeat(100_000) { lines += "--level${it % MailMime.MAX_DEPTH}x not a boundary" }
        for (level in MailMime.MAX_DEPTH - 1 downTo 0) lines += "--level$level--"
        val message = read(*lines.toTypedArray())
        assertEquals(100_000, message.textBody?.lines()?.size)
    }

    /**
     * The labels the user made in Gmail, out of what Takeout writes: not its system labels in any
     * language, its English pseudo-labels, other clients' keywords and folders; nested by `/`.
     */
    @Test
    fun gmailUserLabelsLeaveGmailsOwnOut() {
        val labels = listOf(
            "Inbox", "Posteingang", "Sent", "Spam", "Starred", "Unread", "Opened", "Archived", "Important",
            "Drafts", "Chat", "Category Updates", "category promotions", "IMAP_\$Junk", "[Imap]/Archive",
            "Work", "work", "Trips/2024", "A//B", "A/B/C/D", "x".repeat(MailLabel.MAX_NAME_LENGTH + 1), "Ok\u0007",
            "Category Theory", "\$\$ Bills", "[Club]",
        )
        assertEquals(
            listOf(
                listOf("Work"), listOf("Trips", "2024"), listOf("A", "B"), listOf("A", "B", "C/D"),
                listOf("Category Theory"), listOf("\$\$ Bills"), listOf("[Club]"),
            ),
            GmailUserLabels.of(labels),
        )
        assertTrue(GmailUserLabels.isEnglishExport(listOf("Inbox", "Opened")))
        assertTrue(GmailUserLabels.isEnglishExport(listOf("unread")))
        assertTrue(!GmailUserLabels.isEnglishExport(listOf("Inbox", "Work")), "Inbox is other languages' name too")
        assertTrue(!GmailUserLabels.isEnglishExport(listOf("Posteingang", "Geöffnet")))
    }

}
