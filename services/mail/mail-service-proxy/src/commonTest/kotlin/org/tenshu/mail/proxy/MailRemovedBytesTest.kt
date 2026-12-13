package org.tenshu.mail.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.TResult
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailAttachmentValues
import org.tenshu.mail.MailService
import org.tenshu.mail.proxy.impl.REMOVED_MAIL_BYTES
import org.tenshu.mail.proxy.impl.keepMailBytes
import org.tenshu.mail.proxy.impl.mailAttachmentDataId
import org.tenshu.mail.proxy.impl.publishedMarkerOf
import org.tenshu.mail.proxy.impl.saveMailAttachmentRow
import org.tenshu.mail.syncMail
import org.tenshu.mail.values
import org.tenshu.mail.test.MailTestUser
import org.tenshu.mail.test.MailTestWorld
import org.tenshu.mail.test.environmentFor
import org.tenshu.mail.test.recordingEmitterHolder
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The files of mail pieces whose rows another device removed (`mail-private-email-service.md` §3.8,
 * *Bytes of removed pieces*). The removal arrives as sync applies a tombstone: a `deleteData` with
 * [WriteOrigin.SYNC_INGEST] and no operation of mail's around it.
 */
class MailRemovedBytesTest {

    private suspend fun MailTestUser.service(): MailService = environmentFor(proxy).getService(MailService.ID)

    private suspend fun MailTestUser.syncMail() =
        assertTrue(service().syncMail() is TResult.Success<*>, "syncMail failed")

    private fun MailTestUser.piece(contentId: String, blobId: String, published: Boolean = false): MailAttachment {
        files.writeRawByteArray(MailAttachment.localPathOf(blobId), ByteArray(40) { 7 })
        val row = proxy.sessionContext.saveMailAttachmentRow(
            MailAttachmentValues(
                messageId = "m1",
                contentId = contentId,
                position = 0,
                kind = MailAttachment.Kind.ATTACHMENT,
                blobId = blobId,
                fileName = "a.pdf",
                mimeType = "application/pdf",
                sizeBytes = 40,
            ),
        )
        if (published) files.writeRawByteArray(publishedMarkerOf(row.attachmentId.get()), byteArrayOf(1))
        return row
    }

    private fun MailTestUser.removedByAnotherDevice(row: MailAttachment) =
        proxy.sessionContext.run { deleteData(mailAttachmentDataId(row.attachmentId.get()), WriteOrigin.SYNC_INGEST) }

    private fun MailTestUser.holdsBytes(blobId: String) = files.readBytes(MailAttachment.localPathOf(blobId)) != null

    @Test
    fun aPieceAnotherDeviceRemoved_goesFromDisk_atTheNextSyncMail_withItsPublishedMarker() = runTest {
        val alice = MailTestWorld(backgroundScope).user("alice")
        val row = alice.piece("c1", "blob-1", published = true)

        alice.removedByAnotherDevice(row)
        assertTrue(alice.holdsBytes("blob-1"), "sanity: nothing is deleted where the row goes")
        alice.syncMail()

        assertTrue(!alice.holdsBytes("blob-1"), "the removed piece's bytes stayed on disk")
        assertNull(
            alice.files.readBytes(publishedMarkerOf(row.attachmentId.get())),
            "the marker stayed, so the same row imported again would never declare its edge",
        )
        assertNull(alice.files.readBytes(REMOVED_MAIL_BYTES), "the list kept what the sweep settled")
    }

    /** A draft's copy keeps the `blobId`, and two readings of one file share their source's. */
    @Test
    fun bytesAnotherRowStillNames_stay() = runTest {
        val alice = MailTestWorld(backgroundScope).user("alice")
        val old = alice.piece("c1", "shared")
        alice.piece("c2", "shared")

        alice.removedByAnotherDevice(old)
        alice.syncMail()

        assertTrue(alice.holdsBytes("shared"), "bytes a stored row still names were deleted")
        assertNull(alice.files.readBytes(REMOVED_MAIL_BYTES), "named again, it is off the list")
    }

    @Test
    fun bytesTheContentPlaneStillUploadsFrom_stayUntilTheUploadIsDone() = runTest {
        val (holder, plane) = recordingEmitterHolder()
        val alice = MailTestWorld(backgroundScope).user("alice", blockEmitterHolder = holder)
        val row = alice.piece("c1", "blob-1")
        plane.queued += MailAttachment.localPathOf("blob-1")

        alice.removedByAnotherDevice(row)
        alice.syncMail()
        assertTrue(alice.holdsBytes("blob-1"), "bytes an upload is still owed from were deleted")

        plane.queued.clear()
        alice.syncMail()
        assertTrue(!alice.holdsBytes("blob-1"), "kept for good once the upload was done")
    }

    /**
     * ⚠⚠ An import names derived ids, which a removed row may have named. Its bytes are written
     * before its rows, so a sweep between the two must not take them.
     */
    @Test
    fun bytesAnImportIsWriting_stay_whenASweepRunsBeforeItsRowsLand() = runTest {
        val alice = MailTestWorld(backgroundScope).user("alice")
        val row = alice.piece("c1", "derived")
        alice.removedByAnotherDevice(row)

        // What `ImportMailMessage` does: off the list, then the bytes, and only then the rows.
        alice.proxy.sessionContext.keepMailBytes(alice.files, listOf(row.values()))
        alice.files.writeRawByteArray(MailAttachment.localPathOf("derived"), ByteArray(40) { 7 })
        alice.syncMail()

        assertNotNull(alice.files.readBytes(MailAttachment.localPathOf("derived")), "an import's bytes were swept before its rows landed")
    }

    /**
     * ⚠⚠ The same row written again before the sweep: its edge was freed with the removal, so the
     * marker that says it was declared must go, or the row is never published again.
     */
    @Test
    fun aRowWrittenAgainAfterAnotherDeviceRemovedIt_losesItsPublishedMarker() = runTest {
        val alice = MailTestWorld(backgroundScope).user("alice")
        val row = alice.piece("c1", "derived", published = true)
        alice.removedByAnotherDevice(row)

        alice.proxy.sessionContext.keepMailBytes(alice.files, listOf(row.values()))
        alice.proxy.sessionContext.saveMailAttachmentRow(row.values())
        alice.syncMail()

        assertNull(alice.files.readBytes(publishedMarkerOf(row.attachmentId.get())), "the stale marker stayed")
        assertTrue(alice.holdsBytes("derived"))
    }

    /** A row still held is untouched: its edge is declared, and its marker says so. */
    @Test
    fun aRowWrittenAgainThatWasNeverRemoved_keepsItsMarker() = runTest {
        val alice = MailTestWorld(backgroundScope).user("alice")
        val row = alice.piece("c1", "derived", published = true)
        alice.proxy.sessionContext.keepMailBytes(alice.files, listOf(row.values()))
        assertNotNull(alice.files.readBytes(publishedMarkerOf(row.attachmentId.get())))
    }
}
