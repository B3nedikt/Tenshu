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
    private class Source(
        private val bytes: ByteArray,
        private val chunk: Int = 5,
        private val index: ByteArray? = null,
        override val isServerCopy: Boolean = false,
    ) : MailImportSource {
        override suspend fun readIndex(): ByteArray? = index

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
    private fun recording(into: MutableList<String>): suspend (ByteArray, Int?) -> MailResult<Boolean> = { bytes, _ ->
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

    /**
     * With Thunderbird's index beside the file, each message is imported with its flags there,
     * found by where it starts and checked by its `Message-ID`; a message the index does not
     * surely describe, and every message of a file with no readable index, has none.
     */
    @Test
    fun eachMessageCarriesItsFlagsFromThunderbirdsIndex() = runTest {
        val one = "From - Thu Dec 10 17:53:58 2026\nMessage-ID: <one@x>\nSubject: one\n\n1\n"
        val two = "From \nMessage-ID: <two@x>\nSubject: two\n\n2\n"
        val three = "From \nMessage-ID: <three@x>\nSubject: three\n\n3\n"
        val file = (one + two + three).encodeToByteArray()
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        fun msf(shift: Int) = """
            // <!-- <mdb:mork:z v="1.4"/> -->
            < <(a=c)> (80=ns:msg:db:row:scope:msgs:all)(83=message-id)(88=flags)(9C=storeToken)>
            {1:^80 [1(^83=one@x)(^88=1)(^9C=${0 + shift})][2(^83=two@x)(^88=5)(^9C=${one.length + shift})]
              [3(^83=other@x)(^88=1)(^9C=${one.length + two.length + shift})]}
        """.trimIndent().encodeToByteArray()

        suspend fun flags(source: Source): List<Int?> {
            val got = mutableListOf<Int?>()
            MailImporter { _, flags -> got += flags; MailResult.Success(true) }.import(source)
            return got
        }
        assertEquals(listOf(1, 5, null), flags(Source(file, chunk = 3, index = msf(0))))
        // A byte order mark is part of every offset.
        assertEquals(listOf(1, 5, null), flags(Source(bom + file, chunk = 3, index = msf(bom.size))))
        assertEquals(listOf(null, null, null), flags(Source(file, index = "not an index".encodeToByteArray())))
        assertEquals(listOf(null, null, null), flags(Source(file)))
    }

    /**
     * ⚠⚠ In an IMAP account's offline store, a copy whose `Message-ID` Thunderbird's index no
     * longer lists was deleted or moved on the server: it is left out and counted. Never in a
     * local folder, never a message without an id, and never by an index that lists nothing.
     */
    @Test
    fun aServerCopyTheIndexNoLongerListsIsLeftOut() = runTest {
        val kept = "From \nMessage-ID: <kept@x>\nSubject: kept\n\n1\n"
        val gone = "From \nMessage-ID: <gone@x>\nSubject: gone\n\n2\n"
        val moved = "From \nMessage-ID: <kept@x>\nSubject: an older copy\n\n3\n"
        val noId = "From \nSubject: no id\n\n4\n"
        val last = "From \nMessage-ID: <last@x>\nSubject: last\n\n5\n"
        // Stored after Thunderbird last saved its index: not in it, and not gone.
        val newer = "From \nMessage-ID: <newer@x>\nSubject: newer\n\n6\n"
        val file = (kept + gone + moved + noId + last + newer).encodeToByteArray()
        val lastAt = (kept + gone + moved + noId).length
        val listing = """
            // <!-- <mdb:mork:z v="1.4"/> -->
            < <(a=c)> (80=ns:msg:db:row:scope:msgs:all)(83=message-id)(88=flags)(9C=storeToken)>
            {1:^80 [1(^83=kept@x)(^88=1)(^9C=0)][2(^83=last@x)(^88=1)(^9C=$lastAt)]}
        """.trimIndent().encodeToByteArray()
        val empty = """
            // <!-- <mdb:mork:z v="1.4"/> -->
            < <(a=c)> (80=ns:msg:db:row:scope:msgs:all)(83=message-id)(88=flags)(A0=ns:msg:db:row:scope:dbfolderinfo:all)>
            [1:^A0(^88=0)]
        """.trimIndent().encodeToByteArray()

        suspend fun run(source: Source): Pair<List<String>, MailImportSummary> {
            val got = mutableListOf<String>()
            val summary = MailImporter(recording(got)).import(source)
            return got.map { it.substringAfter("Subject: ").substringBefore("\n") } to summary
        }
        val (imported, summary) = run(Source(file, chunk = 3, index = listing, isServerCopy = true))
        assertEquals(listOf("kept", "an older copy", "no id", "last", "newer"), imported)
        assertEquals(1, summary.notOnServer)
        assertEquals(5, summary.imported)

        assertEquals(6, run(Source(file, index = listing)).first.size, "a local folder left a message out")
        assertEquals(6, run(Source(file, index = empty, isServerCopy = true)).first.size, "an empty index left the folder out")
        assertEquals(6, run(Source(file, isServerCopy = true)).first.size, "no index left a message out")
    }
}
