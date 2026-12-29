package org.tenshu.mail.proxy

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.entity.Entity
import org.tenshu.core.toTByteArray
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailLabel
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailMessageValues
import org.tenshu.mail.MailOrigin
import org.tenshu.mail.MailSecurity
import org.tenshu.mail.MailParty
import org.tenshu.mail.MailService
import org.tenshu.mail.applyMailLabel
import org.tenshu.mail.common.importedMailContentId
import org.tenshu.mail.common.importedMailMessageId
import org.tenshu.mail.contentId
import org.tenshu.mail.importMailMessage
import org.tenshu.mail.isSource
import org.tenshu.mail.mime.MailMime
import org.tenshu.mail.moveMailMessage
import org.tenshu.mail.proxy.impl.ImportedReading
import org.tenshu.mail.proxy.impl.importedMailSourceBlobId
import org.tenshu.mail.proxy.impl.publishedMarker
import org.tenshu.mail.proxy.impl.rereadImportedMail
import org.tenshu.mail.proxy.impl.saveMailAttachmentRow
import org.tenshu.mail.setMailMessageRead
import org.tenshu.mail.syncMail
import org.tenshu.mail.test.MailTestUser
import org.tenshu.mail.test.MailTestWorld
import org.tenshu.mail.test.RecordingTombstoneEmitter
import org.tenshu.mail.test.attachmentRows
import org.tenshu.mail.test.environmentFor
import org.tenshu.mail.test.recordingEmitterHolder
import org.tenshu.sync.common.SyncBlockEmitterHolder
import org.tenshu.mail.test.mailMessage
import org.tenshu.mail.values
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Imported mail read again from its source piece by a newer reader
 * (`mail-private-email-service.md` §3.9 *Reading imported mail again*). An older reader's mistake
 * is stood for by a version-1 reading written with a wrong subject and body.
 */
class MailRereadTest {

    /**
     * The subject as a reader that did not know its charset left it. ⚠ It sorts above the right one,
     * so the merge test cannot pass by the merger's tie-break on the subject.
     */
    private val MISREAD = "Gr\uFFFD\uFFFDe"

    private fun mail(vararg lines: String): ByteArray = lines.joinToString("\r\n").encodeToByteArray()

    /** A message with an HTML body (a body piece) and an attachment, so every kind of piece is read again. */
    private val letter = mail(
        "From: Ana <ana@example.org>",
        "To: Bo <bo@example.org>",
        "Subject: =?utf-8?q?Gr=C3=BC=C3=9Fe?=",
        "Date: Thu, 10 Dec 2026 17:53:58 +0100",
        "Message-ID: <letter-1@example.org>",
        "Content-Type: multipart/mixed; boundary=outer",
        "",
        "--outer",
        "Content-Type: text/html; charset=utf-8",
        "",
        "<p>Bis bald, Ana</p>",
        "--outer",
        "Content-Type: application/pdf",
        "Content-Disposition: attachment; filename=\"plan.pdf\"",
        "",
        "%PDF",
        "--outer--",
    )

    private suspend fun MailTestUser.service(): MailService = environmentFor(proxy).getService(MailService.ID)

    private fun ok(result: TResult<*>, what: String) = assertTrue(result is TResult.Success<*>, "$what failed: $result")

    private fun TestScope.device(
        readerVersion: Int,
        tombstones: RecordingTombstoneEmitter? = null,
        plane: SyncBlockEmitterHolder? = null,
    ): MailTestUser =
        MailTestWorld(backgroundScope).user("alice", tombstoneEmitter = tombstones, readerVersion = readerVersion, blockEmitterHolder = plane)

    /**
     * [raw] as the version-1 reader left it: its rows under the version-1 ids, with [subject] and
     * [html] in place of what the file says when given (an older reader's mistake).
     */
    private suspend fun MailTestUser.importedByVersion1(
        raw: ByteArray,
        subject: String? = null,
        html: String? = null,
        sentAt: Long? = null,
        change: (MailMessageValues) -> MailMessageValues = { it },
    ): String {
        val messageId = importedMailMessageId(raw)
        val mime = MailMime.read(raw)
        val reading = ImportedReading.of(mime, raw.size.toLong(), messageId, readerVersion = 1)!!
        for (piece in reading.attachments) files.writeRawByteArray(MailAttachment.localPathOf(piece.values.blobId), piece.bytes)
        reading.body?.let { body ->
            files.writeRawByteArray(MailAttachment.localPathOf(body.values.blobId), html?.encodeToByteArray() ?: body.bytes)
        }
        files.writeRawByteArray(MailAttachment.localPathOf(reading.source.blobId), raw)
        for (row in reading.rows) {
            val values = if (row.kind == MailAttachment.Kind.BODY && html != null) row.copy(sizeBytes = html.encodeToByteArray().size.toLong()) else row
            proxy.sessionContext.saveMailAttachmentRow(values)
        }
        val values = reading.applyTo(
            (sentAt ?: mime.dateEpochMs!!).let { at ->
                // Dated by the file, as the import dates it, unless the test says otherwise.
                MailMessageValues(messageId = messageId, threadId = messageId, origin = MailOrigin.RECEIVED, sentAtEpochMs = at, receivedAtEpochMs = at, folder = MailFolder.ARCHIVE)
            },
        ).let { if (subject != null) it.copy(subject = subject) else it }.let(change)
        proxy.sessionContext.saveData(MailMessage.create(proxy.sessionContext.context, values))
        return messageId
    }

    private fun MailTestUser.message(messageId: String) = proxy.mailMessage(messageId)!!.values()

    private fun MailTestUser.piecesOf(messageId: String) = proxy.attachmentRows().filter { it.messageId.get() == messageId }

    private fun MailTestUser.bytesOf(row: MailAttachment) = files.readBytes(MailAttachment.localPathOf(row.blobId.get()))?.get()

    @Test
    fun aMessageAnOlderReaderMisread_isReadAgain_keepingWhatTheUserDid() = runTest {
        val tombstones = RecordingTombstoneEmitter()
        val alice = device(readerVersion = 2, tombstones)
        val id = alice.importedByVersion1(letter, subject = MISREAD, html = "<p>Bis bald, Ana Ã</p>")
        val oldPieces = alice.piecesOf(id)
        ok(alice.service().moveMailMessage(id, MailFolder.INBOX), "move")
        ok(alice.service().setMailMessageRead(listOf(id), true), "read")
        ok(alice.service().applyMailLabel(id, MailLabel.STARRED), "star")
        val before = alice.message(id)
        // No mail server to exchange with, so only the re-read can remove the old reading's rows.
        alice.locked = true

        ok(alice.service().syncMail(), "syncMail")

        val after = alice.message(id)
        assertEquals("Grüße", after.subject)
        assertEquals(importedMailContentId(id, 2), after.contentId)
        assertEquals(MailFolder.INBOX, after.folder, "the user's move was undone")
        assertTrue(after.read, "the user's read mark was undone")
        assertEquals(before.threadId, after.threadId)
        assertEquals(before.sentAtEpochMs, after.sentAtEpochMs)
        assertEquals(before.receivedAtEpochMs, after.receivedAtEpochMs)

        val pieces = alice.piecesOf(id)
        assertTrue(pieces.all { it.contentId.get() == after.contentId }, "the old reading's rows stayed")
        val body = pieces.single { it.kind.get() == MailAttachment.Kind.BODY }
        assertEquals("<p>Bis bald, Ana</p>", alice.bytesOf(body)!!.decodeToString())
        val source = pieces.single { it.isSource }
        assertEquals(importedMailSourceBlobId(id), source.blobId.get(), "the source's bytes were copied, not kept")
        assertContentEquals(letter, alice.bytesOf(source))
        assertEquals(
            oldPieces.map { it.attachmentId.get() }.toSet(),
            tombstones.emitted.filter { it.second == MailAttachment.ID }.map { it.first }.toSet(),
            "every old row goes with a tombstone, and only those",
        )
        val oldBody = oldPieces.single { it.kind.get() == MailAttachment.Kind.BODY }
        assertEquals(null, alice.bytesOf(oldBody), "the old reading's bytes stayed")
    }

    @Test
    fun aReadingThatComesOutTheSame_writesNothing() = runTest {
        val tombstones = RecordingTombstoneEmitter()
        val alice = device(readerVersion = 2, tombstones)
        val id = alice.importedByVersion1(letter)
        val before = alice.message(id)
        val pieces = alice.piecesOf(id).map { it.attachmentId.get() }

        ok(alice.service().syncMail(), "syncMail")

        assertEquals(before, alice.message(id))
        assertEquals(pieces, alice.piecesOf(id).map { it.attachmentId.get() })
        assertEquals(emptyList(), tombstones.emitted)
    }

    /** Only a piece's bytes differ: the row's fields alone would not show the mistake. */
    @Test
    fun aMisreadBodyAlone_isReadAgain() = runTest {
        val alice = device(readerVersion = 2)
        val id = alice.importedByVersion1(letter, html = "<p>Bis bald, Ana \uFFFD</p>")

        ok(alice.service().syncMail(), "syncMail")

        assertEquals(importedMailContentId(id, 2), alice.message(id).contentId)
        val body = alice.piecesOf(id).single { it.kind.get() == MailAttachment.Kind.BODY }
        assertEquals("<p>Bis bald, Ana</p>", alice.bytesOf(body)!!.decodeToString())
    }

    /** ⚠⚠ The row does not say which domain a pass is for, so it cannot follow the message to another sender. */
    @Test
    fun aDmarcPass_staysOnlyWithTheSenderItWasStoredWith() = runTest {
        val pass = MailSecurity.ofEdge(spf = "pass", dkim = "pass", dmarc = "pass", arc = "none")
        for (misreadSender in listOf(false, true)) {
            val alice = device(readerVersion = 2)
            val id = alice.importedByVersion1(letter, subject = MISREAD) { row ->
                val parties = if (misreadSender) row.parties.map { if (it.role == MailParty.Role.FROM) it.copy(address = "mallory@evil.example") else it } else row.parties
                row.copy(parties = parties, security = pass)
            }

            ok(alice.service().syncMail(), "syncMail")

            val after = alice.message(id)
            assertEquals("Grüße", after.subject)
            assertEquals(!misreadSender, MailSecurity.isVerifiedSender(after.security))
            assertEquals("pass", MailSecurity.edgeResultsOf(after.security)["spf"], "the other results stay")
        }
    }

    /** Undated, the message was dated by each import's clock, which two devices do not share. */
    @Test
    fun aMessageNotDatedByItsFile_isNotReadAgain() = runTest {
        val alice = device(readerVersion = 2)
        val undated = letter.decodeToString().replace("Date: Thu, 10 Dec 2026 17:53:58 +0100\r\n", "").encodeToByteArray()
        val id = alice.importedByVersion1(undated, subject = MISREAD, sentAt = 1_000)

        ok(alice.service().syncMail(), "syncMail")

        assertEquals(MISREAD, alice.message(id).subject)
    }

    @Test
    fun aSourceCutShort_isNotRead() = runTest {
        val alice = device(readerVersion = 2)
        val id = alice.importedByVersion1(letter, subject = MISREAD)
        alice.files.writeRawByteArray(MailAttachment.localPathOf(importedMailSourceBlobId(id)), letter.copyOf(letter.size / 2))

        ok(alice.service().syncMail(), "syncMail")

        assertEquals(MISREAD, alice.message(id).subject)
        assertEquals(importedMailContentId(id, 1), alice.message(id).contentId)
    }

    /** A newer reading's rows that arrived ahead of their message's row survive the exchange's sweep. */
    @Test
    fun aNewerReadingsRows_aheadOfTheirMessage_surviveTheExchangeSweep() = runTest {
        val alice = device(readerVersion = 1)
        val id = alice.importedByVersion1(letter)
        val ahead = alice.newerReadingArrives(id, readerVersion = 2)

        ok(alice.service().syncMail(), "syncMail")

        val held = alice.piecesOf(id).map { it.attachmentId.get() }.toSet()
        assertTrue(held.containsAll(ahead), "the sweep removed a newer reading's rows on their way")
    }

    /** ... and the re-read's own removal, which takes only older readings' rows. */
    @Test
    fun aNewerReadingsRows_aheadOfTheirMessage_surviveAReRead() = runTest {
        val alice = device(readerVersion = 2)
        val id = alice.importedByVersion1(letter, subject = MISREAD)
        val ahead = alice.newerReadingArrives(id, readerVersion = 3)
        alice.locked = true

        ok(alice.service().syncMail(), "syncMail")

        val pieces = alice.piecesOf(id)
        assertTrue(pieces.map { it.attachmentId.get() }.containsAll(ahead), "the re-read removed a newer reading's rows")
        assertTrue(pieces.none { it.contentId.get() == importedMailContentId(id, 1) }, "the older reading's rows stayed")
    }

    /** The rows a newer reader on another device wrote, synced here before its message row. */
    private fun MailTestUser.newerReadingArrives(messageId: String, readerVersion: Int): Set<String> {
        val reading = ImportedReading.of(MailMime.read(letter), letter.size.toLong(), messageId, readerVersion)!!
        return reading.rows.map { proxy.sessionContext.saveMailAttachmentRow(it).attachmentId.get() }.toSet()
    }

    /**
     * Every row of the new reading declares its own edge on the content plane, the source's too,
     * whose bytes the older source row had already published: a marker per blob let it skip that.
     */
    @Test
    fun theNewReading_isDeclaredRowByRow_theSourceIncluded() = runTest {
        val (holder, plane) = recordingEmitterHolder()
        val alice = device(readerVersion = 2, plane = holder)
        val id = alice.importedByVersion1(letter, subject = MISREAD)
        // The version-1 reading is on the content plane already.
        alice.piecesOf(id).forEach { alice.files.writeRawByteArray(it.publishedMarker, byteArrayOf(1)) }
        alice.locked = true

        ok(alice.service().syncMail(), "syncMail")

        val rows = alice.piecesOf(id)
        assertTrue(rows.all { it.contentId.get() == importedMailContentId(id, 2) }, "the older reading stayed")
        assertEquals(rows.map { it.attachmentId.get() }.toSet(), plane.holders.toSet(), "a row of the new reading declared no edge")
    }

    /** Until the new reading is on the content plane, the older one keeps its rows and its bytes. */
    @Test
    fun anOlderReading_staysUntilTheNewOneIsPublished() = runTest {
        val (holder, plane) = recordingEmitterHolder()
        val alice = device(readerVersion = 2, plane = holder)
        val id = alice.importedByVersion1(letter, subject = MISREAD)
        alice.locked = true
        plane.failing = true

        ok(alice.service().syncMail(), "syncMail")

        assertEquals("Grüße", alice.message(id).subject)
        assertTrue(alice.piecesOf(id).any { it.contentId.get() == importedMailContentId(id, 1) }, "the older reading went first")

        plane.failing = false
        ok(alice.service().syncMail(), "syncMail")

        assertTrue(alice.piecesOf(id).all { it.contentId.get() == importedMailContentId(id, 2) }, "the older reading never went")
    }

    @Test
    fun withTheReaderThatReadIt_nothingIsReadAgain() = runTest {
        val alice = device(readerVersion = 1)
        val id = alice.importedByVersion1(letter, subject = MISREAD)
        ok(alice.service().syncMail(), "syncMail")
        assertEquals(MISREAD, alice.message(id).subject)
    }

    @Test
    fun contentANewerReaderWrote_isLeftAlone() = runTest {
        val alice = device(readerVersion = 2)
        val id = alice.importedByVersion1(letter, subject = MISREAD)
        // As a reader of version 3 on another device left it, its source row with it.
        val newer = alice.message(id).copy(contentId = importedMailContentId(id, 3), editedAtEpochMs = alice.message(id).sentAtEpochMs + 2)
        val source = alice.piecesOf(id).single { it.isSource }.values()
        alice.proxy.sessionContext.saveMailAttachmentRow(source.copy(contentId = newer.contentId))
        alice.proxy.sessionContext.saveData(MailMessage.create(alice.proxy.sessionContext.context, newer))

        ok(alice.service().syncMail(), "syncMail")

        assertEquals(newer, alice.message(id))
    }

    @Test
    fun withoutTheSourcesBytes_theMessageWaits() = runTest {
        val alice = device(readerVersion = 2)
        val id = alice.importedByVersion1(letter, subject = MISREAD)
        alice.files.deleteFile(MailAttachment.localPathOf(importedMailSourceBlobId(id)))

        ok(alice.service().syncMail(), "syncMail")

        assertEquals(MISREAD, alice.message(id).subject)
        assertEquals(importedMailContentId(id, 1), alice.message(id).contentId)
    }

    @Test
    fun anUnsentDraft_isNeverReadAgain() = runTest {
        val alice = device(readerVersion = 2)
        val id = alice.importedByVersion1(letter, subject = MISREAD)
        val draft = alice.message(id).copy(origin = MailOrigin.OWN, sentAtEpochMs = 0)
        alice.proxy.sessionContext.saveData(MailMessage.create(alice.proxy.sessionContext.context, draft))

        ok(alice.service().syncMail(), "syncMail")

        assertEquals(MISREAD, alice.message(id).subject)
    }

    /** The work is shared over runs, each reading what its budget allows, and every message is reached. */
    @Test
    fun aSmallBudget_readsEveryMessageOverSeveralRuns() = runTest {
        val alice = device(readerVersion = 2)
        val ids = (1..3).map { n -> alice.importedByVersion1(letter + "\r\n$n".encodeToByteArray(), subject = MISREAD) }
        val components = MailProxyComponents(
            nowEpochMs = { 0L },
            attachments = MailAttachmentStore(alice.files),
            readerVersion = 2,
        )
        // One message a run: the budget is spent by the first.
        for (run in 1..3) {
            alice.proxy.sessionContext.rereadImportedMail(components, budgetBytes = 1)
            assertEquals(run, ids.count { alice.message(it).subject == "Grüße" }, "after run $run")
        }
    }

    /** Of two readings of one message, the newer reader's wins on every device, whichever arrives last. */
    @Test
    fun theNewerReadersContent_winsTheMergeEitherWayRound() = runTest {
        val alice = device(readerVersion = 2)
        val id = alice.importedByVersion1(letter, subject = MISREAD)
        val old = alice.proxy.mailMessage(id)!!
        ok(alice.service().syncMail(), "syncMail")
        val new = alice.proxy.mailMessage(id)!!
        val merger = MailMessageMerger()
        val context = alice.proxy.sessionContext

        for ((a, b) in listOf(old to new, new to old)) {
            val merged = merger.merge(context, a, b) as Entity<*>
            assertEquals("Grüße", merged.getFieldValue<TString>(MailMessage.Field.SUBJECT).get())
        }
    }

    @Test
    fun aFreshImport_isReadUnderItsReadersIds_andNamesTheOneSourceBlob() = runTest {
        val alice = device(readerVersion = 2)
        ok(alice.service().importMailMessage(letter.toTByteArray(alice.proxy.tContext)), "import")
        val id = importedMailMessageId(letter)
        val message = alice.message(id)

        assertEquals(importedMailContentId(id, 2), message.contentId)
        assertEquals(message.sentAtEpochMs + 1, message.editedAtEpochMs)
        assertEquals(importedMailSourceBlobId(id), alice.piecesOf(id).single { it.isSource }.blobId.get())
    }
}
