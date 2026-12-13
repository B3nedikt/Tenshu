package org.tenshu.mail.common

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.tenshu.mail.mime.MailMbox
import org.tenshu.mail.mime.MailMime

/** [MailMbox]: an mbox export split into its messages as it is read. */
class MailMboxTest {

    /** Splits [file] fed in chunks of [chunk] bytes; a too-large message is `null`. */
    private fun split(file: String, chunk: Int = 7): List<String?> {
        val out = mutableListOf<String?>()
        val mbox = MailMbox { out += it?.decodeToString() }
        val bytes = file.encodeToByteArray()
        var at = 0
        while (at < bytes.size) {
            val piece = bytes.copyOfRange(at, minOf(bytes.size, at + chunk))
            mbox.feed(piece + ByteArray(3), piece.size)
            at += chunk
        }
        mbox.finish()
        return out
    }

    private val file = listOf(
        "From ana@example.org Thu Dec 10 17:53:58 2026",
        "Subject: one",
        "",
        "first body",
        ">From the start, escaped by the exporter.",
        ">>From twice.",
        "",
        "From bob@example.org Fri Dec 11 08:00:00 2026",
        "Subject: two",
        "",
        "second body",
        "",
    ).joinToString("\n")

    @Test
    fun anExportIsSplitIntoItsMessagesInAnyChunkSize() {
        val expected = listOf(
            "Subject: one\n\nfirst body\nFrom the start, escaped by the exporter.\n>From twice.\n",
            "Subject: two\n\nsecond body\n",
        )
        for (chunk in listOf(1, 2, 7, 64, file.length)) assertEquals(expected, split(file, chunk), "chunks of $chunk")
    }

    @Test
    fun crlfLineEndsKeepTheirMessagesWhole() {
        val crlf = "From a@x Thu Dec 10 17:53:58 2026\r\nSubject: one\r\n\r\nbody\r\n\r\nFrom b@x Thu Dec 10 17:53:58 2026\r\nSubject: two\r\n\r\nend"
        assertEquals(listOf("Subject: one\r\n\r\nbody\r\n", "Subject: two\r\n\r\nend"), split(crlf))
    }

    @Test
    fun textBeforeTheFirstSeparatorIsNoMessage() {
        assertEquals(emptyList(), split("junk without a separator\n"))
        assertEquals(listOf("Subject: x\n"), split("junk\n\nFrom a@x Thu\nSubject: x\n"))
    }

    /** ⚠ An unescaped `From ` inside a paragraph is text, a header after it or not. */
    @Test
    fun aFromLineInsideAParagraphDoesNotSplitTheMessage() {
        val file = "From a@x Thu\nSubject: one\n\nI wrote this.\nFrom memory, it went well.\nNote: it did.\n\nFrom b@x Thu\nSubject: two\n\n2\n"
        assertEquals(listOf("Subject: one\n\nI wrote this.\nFrom memory, it went well.\nNote: it did.\n", "Subject: two\n\n2\n"), split(file))
    }

    /**
     * ⚠⚠ Thunderbird writes its separator straight after the message before, with no blank line,
     * and in an IMAP account's offline store often as a bare `From `. Each is a separator, in any
     * chunk size, and the message before keeps its last line.
     */
    @Test
    fun thunderbirdsSeparatorsNeedNoBlankLineBefore() {
        val file = listOf(
            "From - Mon Sep 14 21:53:34 2015",
            "X-Mozilla-Status: 0001",
            "Subject: one",
            "",
            "<p>first</p>",
            "From ",
            "Received: by mx.example",
            "Subject: two",
            "",
            "second",
            "From",
            "Delivered-To: ana@example.org",
            "Subject: three",
            "",
            "third",
            "From - Thu, 10 Dec 2026 17:53:58 +0100",
            "Subject: four",
            "",
            "fourth",
            "",
        ).joinToString("\r\n")
        val expected = listOf(
            "X-Mozilla-Status: 0001\r\nSubject: one\r\n\r\n<p>first</p>\r\n",
            "Received: by mx.example\r\nSubject: two\r\n\r\nsecond\r\n",
            "Delivered-To: ana@example.org\r\nSubject: three\r\n\r\nthird\r\n",
            "Subject: four\r\n\r\nfourth\r\n",
        )
        for (chunk in listOf(1, 3, 7, 64, file.length)) assertEquals(expected, split(file, chunk), "chunks of $chunk")
    }

    /**
     * ⚠⚠ Thunderbird leaves a body line that begins `From ` unescaped. After a blank line, with no
     * header after it, it is text; so is an envelope-shaped line with none, the last line included.
     */
    @Test
    fun aFromLineWithNoHeaderAfterItIsText() {
        val file = listOf(
            "From - Mon Sep 14 21:53:34 2015",
            "Subject: one",
            "",
            "Hello,",
            "",
            "From Monday on, the office is closed.",
            "From - Mon Sep 14 21:53:34 2015",
            "was the date.",
            "From ",
            "",
            "From ana@x Thu Dec 10 17:53:58 2026",
        ).joinToString("\n")
        val body = file.substringAfter("2015\n")
        assertEquals(listOf(body), split(file))
    }

    /** ⚠ A header line too long for any message spoils its own message, not the one before it. */
    @Test
    fun aTooLongLineAfterASeparatorSpoilsOnlyItsOwnMessage() {
        val out = mutableListOf<ByteArray?>()
        val mbox = MailMbox { out += it }
        mbox.feed("From - Thu Dec 10 17:53:58 2026\nSubject: small\n\nok\nFrom - Thu Dec 10 17:53:58 2026\nX-Long: ".encodeToByteArray())
        val piece = ByteArray(1024 * 1024) { 'a'.code.toByte() }
        repeat(MailMime.MAX_BYTES / piece.size + 2) { mbox.feed(piece) }
        mbox.feed("\n\nbody\nFrom - Thu Dec 10 17:53:58 2026\nSubject: after\n\nyes\n".encodeToByteArray())
        mbox.finish()
        assertEquals(3, out.size)
        assertEquals("Subject: small\n\nok\n", out[0]?.decodeToString())
        assertNull(out[1])
        assertEquals("Subject: after\n\nyes\n", out[2]?.decodeToString())
    }

    /** ⚠ A message larger than a message may be is never held: it is counted, and the rest go on. */
    @Test
    fun aMessageTooLargeIsSkippedAndTheNextStillArrives() {
        val out = mutableListOf<ByteArray?>()
        val mbox = MailMbox { out += it }
        mbox.feed("From a@x Thu\nSubject: big\n\n".encodeToByteArray())
        val line = ByteArray(1024 * 1024) { 'a'.code.toByte() }.also { it[it.size - 1] = '\n'.code.toByte() }
        repeat(MailMime.MAX_BYTES / line.size + 2) { mbox.feed(line) }
        mbox.feed("\nFrom b@x Thu\nSubject: small\n\nok\n".encodeToByteArray())
        mbox.finish()
        assertEquals(2, out.size)
        assertNull(out[0])
        assertEquals("Subject: small\n\nok\n", out[1]?.decodeToString())
    }

    /**
     * Each message is handed over with where its separator line starts in the file, however the
     * file is chunked: Thunderbird's index finds a message by it.
     */
    @Test
    fun eachMessageComesWithWhereItStarts() {
        val file = "From - Thu Dec 10 17:53:58 2026\nSubject: one\n\nFrom inside the body\n" +
            "From \nSubject: two\n\n2\n\nFrom - Thu Dec 10 17:53:58 2026\r\nSubject: three\r\n\r\n3\r\n"
        val bytes = file.encodeToByteArray()
        for (chunk in listOf(1, 7, bytes.size)) {
            val offsets = mutableListOf<Long>()
            lateinit var mbox: MailMbox
            mbox = MailMbox { offsets += mbox.offset }
            bytes.toList().chunked(chunk).forEach { mbox.feed(it.toByteArray()) }
            mbox.finish()
            val expected = listOf(0, file.indexOf("From \nSubject: two"), file.indexOf("From - Thu Dec 10 17:53:58 2026\r")).map { it.toLong() }
            assertEquals(expected, offsets, "chunks of $chunk")
        }
    }
}
