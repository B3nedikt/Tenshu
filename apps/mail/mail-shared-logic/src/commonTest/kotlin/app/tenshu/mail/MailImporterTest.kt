package app.tenshu.mail

import app.tenshu.error.ErrorCopyKey
import app.tenshu.mail.data.MailImportSource
import app.tenshu.mail.data.MailImportSummary
import app.tenshu.mail.data.MailImporter
import app.tenshu.mail.model.MailResult
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [MailImporter]: a file of mail, read in chunks, handed to Mail one message at a time. */
class MailImporterTest {

    /** [bytes] in chunks of [chunk], as a platform file source reads them. */
    private class Source(private val bytes: ByteArray, private val chunk: Int = 5) : MailImportSource {
        override suspend fun read(onChunk: suspend (chunk: ByteArray, length: Int) -> Unit) {
            var at = 0
            val buffer = ByteArray(chunk)
            while (at < bytes.size) {
                val length = minOf(chunk, bytes.size - at)
                bytes.copyInto(buffer, 0, at, at + length)
                onChunk(buffer, length)
                at += length
            }
        }
    }

    /** Records each message; refuses those whose text contains `refuse`, leaves out `deleted`. */
    private fun recording(into: MutableList<String>): suspend (ByteArray) -> MailResult<Boolean> = { bytes ->
        val text = bytes.decodeToString()
        into += text
        if ("refuse" in text) MailResult.Failure(ErrorCopyKey("error_refused")) else MailResult.Success("deleted" !in text)
    }

    /**
     * A file's Gmail labels are in English when one of its first messages carries `Opened` or
     * `Unread` where Takeout writes them. Gmail's other names, or none, say nothing.
     */
    @Test
    fun aTakeoutFileIsInEnglishWhenItsFirstMessagesSaySo() = runTest {
        fun mbox(vararg labels: String) =
            labels.withIndex().joinToString("") { (n, l) -> "From x Thu\nX-GM-THRID: $n\nX-Gmail-Labels: $l\nSubject: s\n\nb\n\n" }.encodeToByteArray()
        assertTrue(MailImporter.scan(Source(mbox("Work", "Inbox,Opened"))).gmailLabelsInEnglish)
        assertTrue(!MailImporter.scan(Source(mbox("Work", "Posteingang,Geöffnet", "Inbox"))).gmailLabelsInEnglish)
        // Where an exporter does not write it, a sender's own `X-Gmail-Labels` counts for nothing.
        val forged = "From x Thu\nSubject: s\nX-GM-THRID: 1\nX-Gmail-Labels: Opened\n\nb\n\n".encodeToByteArray()
        assertTrue(!MailImporter.scan(Source(forged)).gmailLabelsInEnglish)
        // Only the first messages are read.
        val late = mbox(*Array(MailImporter.SCAN_LIMIT) { "Work" }) + mbox("Opened")
        assertTrue(!MailImporter.scan(Source(late, chunk = 4096)).gmailLabelsInEnglish)
    }

    /**
     * The mailbox a file came from is the address most of its messages were delivered to, read
     * without importing anything; no address leads, no answer.
     */
    @Test
    fun theLikelyOwnAddressIsTheOneMostMailWasDeliveredTo() = runTest {
        fun mbox(vararg to: String) = to.joinToString("") { "From x Thu\nDelivered-To: $it\nSubject: s\n\nb\n\n" }.encodeToByteArray()
        assertEquals("ana@example.org", MailImporter.scan(Source(mbox("Ana@Example.org", "ana@example.org", "bo@x.example"))).likelyOwnAddress)
        assertEquals(null, MailImporter.scan(Source(mbox("a@x.example", "b@x.example"))).likelyOwnAddress)
        assertEquals(null, MailImporter.scan(Source("Subject: none\n\nb".encodeToByteArray())).likelyOwnAddress)
        // Only the first messages are read: a large export is not read through twice.
        val many = mbox(*Array(MailImporter.SCAN_LIMIT) { "ana@example.org" }) + mbox(*Array(MailImporter.SCAN_LIMIT + 1) { "bo@x.example" })
        assertEquals("ana@example.org", MailImporter.scan(Source(many, chunk = 4096)).likelyOwnAddress)
    }

    /** A message the exporter had deleted is counted apart: neither imported nor a failure. */
    @Test
    fun aMessageLeftOutAsDeletedIsCountedApart() = runTest {
        val file = "From a@x Thu\nSubject: one\n\n1\n\nFrom b@x Thu\nSubject: deleted\n\n2\n"
        val summary = MailImporter(recording(mutableListOf())).import(Source(file.encodeToByteArray()))
        assertEquals(MailImportSummary(imported = 1, tooLarge = 0, failed = 0, deleted = 1), summary)
    }

    @Test
    fun anMboxIsImportedMessageByMessage() = runTest {
        val got = mutableListOf<String>()
        val progress = mutableListOf<MailImportSummary>()
        val file = "From a@x Thu\nSubject: one\n\n1\n\nFrom b@x Thu\nSubject: refuse\n\n2\n\nFrom c@x Thu\nSubject: three\n\n3\n"
        val summary = MailImporter(recording(got)).import(Source(file.encodeToByteArray())) { progress += it }

        assertEquals(listOf("Subject: one\n\n1\n", "Subject: refuse\n\n2\n", "Subject: three\n\n3\n"), got)
        assertEquals(MailImportSummary(imported = 2, tooLarge = 0, failed = 1), summary)
        assertEquals(3, progress.size, "progress after each message")
    }

    @Test
    fun anythingElseIsOneMessage() = runTest {
        val got = mutableListOf<String>()
        val eml = "Subject: one\r\n\r\nFrom the start of a line, not a separator.\r\n"
        val summary = MailImporter(recording(got)).import(Source(eml.encodeToByteArray(), chunk = 3))
        assertEquals(listOf(eml), got)
        assertEquals(MailImportSummary(1, 0, 0), summary)
    }

    /** The format is told from enough bytes, however the source chunks them, past a byte order mark. */
    @Test
    fun anMboxIsToldFromTinyFirstChunksAndPastAByteOrderMark() = runTest {
        val mbox = "From a@x Thu\nSubject: one\n\n1\n\nFrom b@x Thu\nSubject: two\n\n2\n"
        for (bytes in listOf(mbox.encodeToByteArray(), byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + mbox.encodeToByteArray())) {
            val got = mutableListOf<String>()
            MailImporter(recording(got)).import(Source(bytes, chunk = 1))
            assertEquals(listOf("Subject: one\n\n1\n", "Subject: two\n\n2\n"), got)
        }
        // Shorter than a separator: one message.
        val got = mutableListOf<String>()
        MailImporter(recording(got)).import(Source("Hi".encodeToByteArray(), chunk = 1))
        assertEquals(listOf("Hi"), got)
    }

    @Test
    fun anEmptyFileImportsNothing() = runTest {
        val got = mutableListOf<String>()
        assertEquals(MailImportSummary(0, 0, 0), MailImporter(recording(got)).import(Source(ByteArray(0))))
        assertEquals(emptyList(), got)
    }
}
