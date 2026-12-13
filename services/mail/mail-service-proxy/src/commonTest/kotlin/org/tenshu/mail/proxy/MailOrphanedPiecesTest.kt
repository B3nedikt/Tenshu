package org.tenshu.mail.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.TResult
import org.tenshu.core.time.HybridLogicalClock
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailAttachmentValues
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailParty
import org.tenshu.mail.MailService
import org.tenshu.mail.deleteMailMessage
import org.tenshu.mail.proxy.impl.saveMailAttachmentRow
import org.tenshu.mail.saveMailDraft
import org.tenshu.mail.syncMail
import org.tenshu.mail.test.FakeReapOrdering
import org.tenshu.mail.test.MailTestUser
import org.tenshu.mail.test.MailTestWorld
import org.tenshu.mail.test.RecordingTombstoneEmitter
import org.tenshu.mail.test.attachmentRows
import org.tenshu.mail.test.environmentFor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Pieces of a message deleted for good that reach a device after the delete: written on a device
 * that had not yet seen it (`mail-private-email-service.md` §3.8, *Delete-for-good and the pieces
 * that arrive after it*). Sync's answers are set by hand ([FakeReapOrdering]).
 */
class MailOrphanedPiecesTest {

    private val longText = "Paragraph. ".repeat(2_000)

    private class Device(val user: MailTestUser, val sync: FakeReapOrdering, val tombstones: RecordingTombstoneEmitter)

    private fun MailTestWorld.device(): Device {
        val sync = FakeReapOrdering()
        val tombstones = RecordingTombstoneEmitter(reapOrdering = sync.ordering)
        return Device(user("alice", tombstoneEmitter = tombstones), sync, tombstones)
    }

    private suspend fun MailTestUser.service(): MailService = environmentFor(proxy).getService(MailService.ID)

    private fun ok(result: TResult<*>, what: String) = assertTrue(result is TResult.Success<*>, "$what failed: $result")

    private fun Device.hlc(millis: Long) = HybridLogicalClock.create(user.proxy.tContext, millis, 0L, "device-b")

    /** The message [messageId] is tombstoned here at [millis]. */
    private fun Device.tombstoned(messageId: String, millis: Long) {
        sync.deletionPoints[MailMessage.ID to messageId] = hlc(millis)
    }

    /**
     * A piece of [messageId] arriving by sync, with its bytes, last written at [writtenAt]: what a
     * device that had not seen a delete writes when it adds a file or edits a long body.
     */
    private fun Device.arrives(messageId: String, contentId: String, kind: String, writtenAt: Long): MailAttachment {
        val blobId = "$contentId-$kind"
        user.files.writeRawByteArray(MailAttachment.localPathOf(blobId), ByteArray(40) { 3 })
        val values = MailAttachmentValues(
            messageId = messageId,
            contentId = contentId,
            position = 0,
            kind = kind,
            blobId = blobId,
            fileName = if (kind == MailAttachment.Kind.BODY) "body.txt" else "a.pdf",
            mimeType = if (kind == MailAttachment.Kind.BODY) "text/plain" else "application/pdf",
            sizeBytes = 40,
        )
        val row = user.proxy.sessionContext.saveMailAttachmentRow(values)
        sync.versions[MailAttachment.ID to MailAttachment.idFor(values)] = hlc(writtenAt)
        return row
    }

    private suspend fun Device.syncMail() = ok(user.service().syncMail(), "syncMail")

    private fun Device.holds(row: MailAttachment) =
        user.proxy.attachmentRows().any { it.attachmentId.get() == row.attachmentId.get() }

    private fun Device.holdsBytesOf(row: MailAttachment) =
        user.files.readBytes(MailAttachment.localPathOf(row.blobId.get())) != null

    private fun Device.tombstonedPieces() = tombstones.emitted.filter { it.second == MailAttachment.ID }.map { it.first }

    @Test
    fun aPieceArrivingAfterItsMessagesTombstone_isRemoved_withATombstoneAndItsBytes() = runTest {
        val alice = MailTestWorld(backgroundScope).device()
        ok(alice.user.service().saveMailDraft("m1", listOf(), "Hello", longText), "saveMailDraft")
        ok(alice.user.service().deleteMailMessage("m1"), "delete")
        alice.tombstoned("m1", millis = 100)
        alice.tombstones.emitted.clear()

        // Written on a device that had not seen the delete, so at a point below it.
        val file = alice.arrives("m1", "late", MailAttachment.Kind.ATTACHMENT, writtenAt = 90)
        val body = alice.arrives("m1", "late", MailAttachment.Kind.BODY, writtenAt = 90)
        alice.syncMail()

        assertTrue(alice.user.proxy.attachmentRows().isEmpty(), "a piece of a deleted message stayed")
        assertTrue(!alice.holdsBytesOf(file) && !alice.holdsBytesOf(body), "the bytes stayed")
        assertEquals(
            setOf(file.attachmentId.get(), body.attachmentId.get()),
            alice.tombstonedPieces().toSet(),
            "a piece went without a tombstone, so its content edge stays on the relay",
        )
        assertEquals(
            mapOf(file.attachmentId.get() to alice.hlc(100), body.attachmentId.get() to alice.hlc(100)),
            alice.tombstones.stampedAt.toMap(),
            "a tombstone stamped later than the delete would outrank a recreated message's piece everywhere",
        )
    }

    /** A slice-snapshot row has no version yet, and may belong to the message recreated after the delete. */
    @Test
    fun aPieceWithNoVersion_isKept_evenIfItsMessageIsTombstoned() = runTest {
        val alice = MailTestWorld(backgroundScope).device()
        alice.tombstoned("m1", millis = 100)
        val piece = alice.arrives("m1", "c1", MailAttachment.Kind.BODY, writtenAt = 90)
        alice.sync.versions.remove(MailAttachment.ID to piece.attachmentId.get())
        alice.syncMail()

        assertTrue(alice.holds(piece), "a piece with no version was removed")
        assertTrue(alice.holdsBytesOf(piece))
        assertEquals(emptyList(), alice.tombstonedPieces())
    }

    @Test
    fun aPieceWhoseMessageHasNotArrived_isKept() = runTest {
        val alice = MailTestWorld(backgroundScope).device()
        val piece = alice.arrives("m1", "c1", MailAttachment.Kind.BODY, writtenAt = 90)
        alice.syncMail()

        assertTrue(alice.holds(piece), "a piece whose message is still on its way was removed")
        assertTrue(alice.holdsBytesOf(piece))
        assertEquals(emptyList(), alice.tombstonedPieces())
    }

    @Test
    fun aLiveMessagesPieces_areUntouched() = runTest {
        val alice = MailTestWorld(backgroundScope).device()
        ok(alice.user.service().saveMailDraft("m1", listOf(MailParty.to("someone")), "Hello", longText), "saveMailDraft")
        val pieces = alice.user.proxy.attachmentRows()
        assertEquals(1, pieces.size)
        // An older incarnation of the message was deleted; this one is here.
        alice.tombstoned("m1", millis = 100)
        alice.syncMail()

        assertEquals(pieces.map { it.attachmentId.get() }, alice.user.proxy.attachmentRows().map { it.attachmentId.get() })
        assertTrue(alice.holdsBytesOf(pieces.single()))
        assertEquals(emptyList(), alice.tombstonedPieces())
    }

    /** The message imported or collected again after the delete: its row is newer still, and coming. */
    @Test
    fun aPieceNewerThanItsMessagesTombstone_isKept() = runTest {
        val alice = MailTestWorld(backgroundScope).device()
        alice.tombstoned("m1", millis = 100)
        val piece = alice.arrives("m1", "c1", MailAttachment.Kind.BODY, writtenAt = 110)
        alice.syncMail()

        assertTrue(alice.holds(piece), "a piece of the recreated message was removed")
        assertNotNull(alice.user.files.readBytes(MailAttachment.localPathOf(piece.blobId.get())))
        assertEquals(emptyList(), alice.tombstonedPieces())
    }

    /** With no sync there is no tombstone to know of, and nothing is removed. */
    @Test
    fun withoutSync_nothingIsRemoved() = runTest {
        // The answers are set, but the host's emitter carries no ordering to ask.
        val bare = Device(MailTestWorld(backgroundScope).user("alice"), FakeReapOrdering(), RecordingTombstoneEmitter())
        bare.tombstoned("m1", millis = 100)
        val piece = bare.arrives("m1", "c1", MailAttachment.Kind.BODY, writtenAt = 90)
        bare.syncMail()

        assertTrue(bare.holds(piece))
    }
}
