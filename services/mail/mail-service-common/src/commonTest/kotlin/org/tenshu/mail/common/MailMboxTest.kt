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
        assertEquals(listOf("x\n"), split("junk\n\nFrom a@x Thu\nx\n"))
    }

    /** ⚠ An unescaped `From ` inside a paragraph is text: only one after a blank line separates. */
    @Test
    fun aFromLineInsideAParagraphDoesNotSplitTheMessage() {
        val file = "From a@x Thu\nSubject: one\n\nI wrote this.\nFrom memory, it went well.\n\nFrom b@x Thu\nSubject: two\n\n2\n"
        assertEquals(listOf("Subject: one\n\nI wrote this.\nFrom memory, it went well.\n", "Subject: two\n\n2\n"), split(file))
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
}
