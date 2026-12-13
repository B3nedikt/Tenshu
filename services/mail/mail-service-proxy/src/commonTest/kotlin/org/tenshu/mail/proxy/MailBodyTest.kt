package org.tenshu.mail.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.InvalidParameter
import org.tenshu.core.TByteArray
import org.tenshu.core.TResult
import org.tenshu.core.toTByteArray
import org.tenshu.mail.Bytes
import org.tenshu.mail.ContentRef
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailBodyFormat
import org.tenshu.mail.SendMailMessage
import org.tenshu.mail.AddMailAttachment
import org.tenshu.mail.MailAttachmentValues
import org.tenshu.mail.MailMessageValues
import org.tenshu.mail.MailOrigin
import org.tenshu.mail.MailSecurity
import org.tenshu.mail.MailFolder
import org.tenshu.mail.isUnsentDraft
import org.tenshu.mail.proxy.impl.saveMailAttachmentRow
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailParty
import org.tenshu.mail.MailService
import org.tenshu.mail.MailSyncResult
import org.tenshu.mail.SaveMailDraft
import org.tenshu.mail.addMailAttachment
import org.tenshu.mail.common.ATTACHMENTS_ENVELOPE_VERSION
import org.tenshu.mail.common.BODY_PART_ENVELOPE_VERSION
import org.tenshu.mail.common.receivedMailMessageId
import org.tenshu.mail.deleteMailMessage
import org.tenshu.mail.getMailAttachmentData
import org.tenshu.mail.proxy.impl.mintedMarkerOf
import org.tenshu.mail.proxy.impl.publishMailContent
import org.tenshu.mail.proxy.impl.publishedMarkerOf
import org.tenshu.mail.proxy.impl.toEnvelope
import org.tenshu.mail.publishMailDraft
import org.tenshu.mail.removeMailAttachment
import org.tenshu.mail.saveMailDraft
import org.tenshu.mail.sendMailMessage
import org.tenshu.mail.syncMail
import org.tenshu.mail.values
import org.tenshu.mail.test.MailTestUser
import org.tenshu.mail.test.MailTestWorld
import org.tenshu.mail.test.RecordingTombstoneEmitter
import org.tenshu.mail.test.attachmentRows
import org.tenshu.mail.test.attachmentsOf
import org.tenshu.mail.test.bodyPieceOf
import org.tenshu.mail.test.environmentFor
import org.tenshu.mail.test.mailMessage
import org.tenshu.mail.test.recordingEmitterHolder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Bodies too long or too rich for the row, and the content plane every piece's bytes are published
 * to (`mail-private-email-service.md` §3.6 *Toward parity* item 1, §3.8).
 */
class MailBodyTest {

    private suspend fun MailTestUser.service(): MailService = environmentFor(proxy).getService(MailService.ID)

    private fun ok(result: TResult<*>, what: String) = assertTrue(result is TResult.Success<*>, "$what failed: $result")

    private fun reason(result: TResult<*>): Pair<String, String> {
        assertTrue(result is TResult.Failure<*>, "expected a failure, got $result")
        val error = result.error
        assertTrue(error is InvalidParameter, "expected InvalidParameter, got $error")
        return error.name.get() to error.reason.get()
    }

    private suspend fun MailTestUser.draft(
        id: String,
        to: List<MailTestUser> = emptyList(),
        body: String = "Hi",
        html: String? = null,
    ) = ok(service().saveMailDraft(id, to.map { MailParty.to(it.fingerprint) }, "Hello", body, htmlBody = html), "$name: saveMailDraft")

    private suspend fun MailTestUser.attach(id: String, fileName: String, bytes: ByteArray) =
        ok(service().addMailAttachment(id, fileName, "application/pdf", bytes.toTByteArray(proxy.tContext)), "$name: addMailAttachment")

    private suspend fun MailTestUser.bytesOf(piece: MailAttachment): ByteArray? {
        val result = service().getMailAttachmentData(piece.attachmentId.get())
        assertTrue(result is TResult.Success<*>, "$name: getMailAttachmentData failed: $result")
        return (result.value as? TByteArray)?.get()
    }

    private suspend fun MailTestUser.sync(): MailSyncResult {
        val result = service().syncMail()
        assertTrue(result is TResult.Success<*>, "$name: syncMail failed: $result")
        return assertNotNull(result.value as? MailSyncResult)
    }

    private val longText = "Paragraph. ".repeat(2_000)

    // ---- the draft --------------------------------------------------------------------------------

    @Test
    fun aShortPlainBodyStaysWholeOnTheRow() = runTest {
        val alice = MailTestWorld(backgroundScope).user("alice")
        alice.draft("m1", body = "Lunch on Thursday?")

        val message = alice.proxy.mailMessage("m1")!!
        assertEquals(MailBodyFormat.INLINE, message.bodyFormat.get())
        assertEquals("Lunch on Thursday?", message.body.get())
        assertEquals("", message.contentId.get(), "a message with nothing off the row has no content version")
        assertTrue(alice.proxy.attachmentRows().isEmpty())
    }

    @Test
    fun aLongPlainBodyGoesOffTheRow_andTheRowKeepsItsStart() = runTest {
        val alice = MailTestWorld(backgroundScope).user("alice")
        alice.draft("m1", body = longText)

        val message = alice.proxy.mailMessage("m1")!!
        assertEquals(MailBodyFormat.TEXT, message.bodyFormat.get())
        assertEquals(longText.take(MailBodyFormat.INLINE_MAX_CHARS), message.body.get())
        assertNotEquals("", message.contentId.get())
        assertEquals(0L, message.attachmentCount.get(), "the body piece is not an attachment")

        val piece = assertNotNull(alice.proxy.bodyPieceOf("m1"))
        assertEquals(MailAttachment.Kind.BODY, piece.kind.get())
        assertEquals(MailAttachment.bodyIdFor(message.contentId.get()), piece.attachmentId.get())
        assertEquals(MailBodyFormat.TEXT, piece.mimeType.get())
        assertContentEquals(longText.encodeToByteArray(), alice.bytesOf(piece))
        assertEquals(emptyList(), alice.proxy.attachmentsOf("m1"))
        assertEquals(
            ("Hello".length + MailBodyFormat.INLINE_MAX_CHARS + longText.length).toLong(),
            message.sizeBytes.get(),
        )
    }

    @Test
    fun anHtmlBodyIsKeptWhole_andTheRowHoldsAPlainReadingOfIt() = runTest {
        val alice = MailTestWorld(backgroundScope).user("alice")
        val html = "<html><head><style>p{}</style></head><body><p>Hi <b>Bob</b>,</p><script>alert(1)</script><p>See you &amp; bye</p></body></html>"
        alice.draft("m1", body = "", html = html)

        val message = alice.proxy.mailMessage("m1")!!
        assertEquals(MailBodyFormat.HTML, message.bodyFormat.get())
        assertEquals("Hi Bob,\n\nSee you & bye", message.body.get())
        assertEquals("Hi Bob, See you & bye", message.preview.get())
        val piece = assertNotNull(alice.proxy.bodyPieceOf("m1"))
        assertEquals(MailBodyFormat.HTML, piece.mimeType.get())
        assertContentEquals(html.encodeToByteArray(), alice.bytesOf(piece))
    }

    /**
     * ⚠⚠ A changed off-row body is a new version of the content: a new `contentId`, the body piece
     * and every attachment under it, so the merge can never pair one device's body with another's
     * attachments. An unchanged body keeps the version.
     */
    @Test
    fun aChangedBodyIsANewContentVersion_carryingTheAttachments_andAnUnchangedOneIsNot() = runTest {
        val alice = MailTestWorld(backgroundScope).user("alice")
        alice.draft("m1", body = longText)
        alice.attach("m1", "a.pdf", ByteArray(10) { it.toByte() })
        val before = alice.proxy.mailMessage("m1")!!.contentId.get()
        val blob = alice.proxy.attachmentsOf("m1").single().blobId.get()

        alice.draft("m1", body = longText)
        assertEquals(before, alice.proxy.mailMessage("m1")!!.contentId.get(), "an unchanged body made a new version")

        alice.draft("m1", body = longText + "P.S.")
        val after = alice.proxy.mailMessage("m1")!!
        assertNotEquals(before, after.contentId.get())
        val attachment = alice.proxy.attachmentsOf("m1").single()
        assertEquals(after.contentId.get(), attachment.contentId.get())
        assertEquals(blob, attachment.blobId.get(), "the attachment's bytes are named again, not copied")
        assertEquals(1L, after.attachmentCount.get())
        assertContentEquals((longText + "P.S.").encodeToByteArray(), alice.bytesOf(alice.proxy.bodyPieceOf("m1")!!))
    }

    /**
     * ⚠⚠ Autosaving a long draft keeps one version, not one per save: the device that minted a
     * version collects it once its message row has moved past it, rows with tombstones and the
     * body bytes, and keeps the attachment bytes the current version still names.
     */
    /**
     * A new version carries the draft's attachment under a row of its own, naming the same blob.
     * That row declares its own edge on the content plane: the blob was published already, by the
     * row the collected version held, and once that row goes only the new one keeps the bytes.
     */
    @Test
    fun anAttachmentCarriedIntoANewVersion_declaresItsEdgeByItsNewRow() = runTest {
        val (holder, plane) = recordingEmitterHolder()
        val alice = MailTestWorld(backgroundScope).user("alice", blockEmitterHolder = holder)
        alice.draft("m1", body = longText)
        alice.attach("m1", "a.pdf", ByteArray(10) { it.toByte() })
        ok(alice.service().syncMail(), "syncMail")
        val first = alice.proxy.attachmentsOf("m1").single()
        assertTrue(first.attachmentId.get() in plane.holders, "set up: the attachment was never published")

        alice.draft("m1", body = longText + 1)
        ok(alice.service().syncMail(), "syncMail")

        val carried = alice.proxy.attachmentsOf("m1").single()
        assertEquals(first.blobId.get(), carried.blobId.get(), "set up: the new version should carry the same blob")
        assertNotEquals(first.attachmentId.get(), carried.attachmentId.get(), "set up: the new version should have its own row")
        assertTrue(carried.attachmentId.get() in plane.holders, "the carried attachment's row declared no edge")
    }

    @Test
    fun autosavingALongDraftCollectsTheVersionsThisDeviceMinted() = runTest {
        val tombstones = RecordingTombstoneEmitter()
        val alice = MailTestWorld(backgroundScope).user("alice", tombstoneEmitter = tombstones)
        alice.draft("m1", body = longText)
        // Named no attachment, so not collected below (aVersionWithOtherAttachmentsIsNotCollected).
        val beforeTheFile = alice.proxy.mailMessage("m1")!!.contentId.get()
        alice.attach("m1", "a.pdf", ByteArray(10) { it.toByte() })
        val attachmentBlob = alice.proxy.attachmentsOf("m1").single().blobId.get()
        alice.draft("m1", body = longText + 0)
        val firstBodyRow = alice.proxy.bodyPieceOf("m1")!!
        val firstBody = firstBodyRow.blobId.get()
        // As if published: this world has no content plane.
        alice.files.writeRawByteArray(publishedMarkerOf(firstBodyRow.attachmentId.get()), byteArrayOf(1))

        for (n in 1..5) alice.draft("m1", body = longText + n)

        val message = alice.proxy.mailMessage("m1")!!
        val rows = alice.proxy.attachmentRows().filter { it.messageId.get() == "m1" }
        assertEquals(setOf(beforeTheFile, message.contentId.get()), rows.map { it.contentId.get() }.toSet(), "superseded versions stayed")
        assertEquals(3, rows.size)
        assertNull(alice.files.readBytes(MailAttachment.localPathOf(firstBody)), "a superseded body's bytes stayed")
        val keptBody = rows.single { it.contentId.get() == beforeTheFile && it.kind.get() == MailAttachment.Kind.BODY }
        assertNotNull(alice.files.readBytes(MailAttachment.localPathOf(keptBody.blobId.get())), "bytes a kept version names went")
        assertNotNull(alice.files.readBytes(MailAttachment.localPathOf(attachmentBlob)), "the attachment's bytes went")
        assertContentEquals((longText + 5).encodeToByteArray(), alice.bytesOf(alice.proxy.bodyPieceOf("m1")!!))
        assertNull(alice.files.readBytes(publishedMarkerOf(firstBodyRow.attachmentId.get())), "a collected body is still noted as published")
        // Six versions collected (the attach's and five saves'), each a body and an attachment row.
        assertEquals(12, tombstones.emitted.count { it.second == MailAttachment.ID }, "collected rows and tombstones differ")
    }

    /**
     * ⚠⚠ A version another device minted is never kept, even by a save that changes nothing in
     * it: that device may collect it. A copy is written instead, and the other device's version is
     * left for that device to collect.
     */
    @Test
    fun aVersionAnotherDeviceMinted_isCopied_andNeverCollectedHere() = runTest {
        val alice = MailTestWorld(backgroundScope).user("alice")
        alice.draft("m1", body = longText)
        val theirs = alice.proxy.mailMessage("m1")!!.contentId.get()
        // As if the version had arrived by sync: this device did not mint it.
        alice.files.deleteFile(mintedMarkerOf(theirs))

        alice.draft("m1", body = longText)
        val copy = alice.proxy.mailMessage("m1")!!.contentId.get()
        assertNotEquals(theirs, copy, "kept a version another device minted")
        assertContentEquals(longText.encodeToByteArray(), alice.bytesOf(alice.proxy.bodyPieceOf("m1")!!))

        alice.draft("m1", body = longText + "!")
        val versions = alice.proxy.attachmentRows().filter { it.messageId.get() == "m1" }.map { it.contentId.get() }.toSet()
        assertTrue(theirs in versions, "collected a version another device minted")
        assertTrue(copy !in versions, "this device's own copy was not collected")
    }

    /** The same for a short body with attachments: a save keeps only a version this device minted. */
    @Test
    fun anInlineDraftsAttachmentsAreCopied_fromAVersionAnotherDeviceMinted() = runTest {
        val alice = MailTestWorld(backgroundScope).user("alice")
        alice.draft("m1", body = "Short")
        alice.attach("m1", "a.pdf", ByteArray(10))
        val theirs = alice.proxy.mailMessage("m1")!!.contentId.get()
        alice.draft("m1", body = "Short.")
        assertEquals(theirs, alice.proxy.mailMessage("m1")!!.contentId.get(), "a version this device minted was not kept")

        alice.files.deleteFile(mintedMarkerOf(theirs))
        alice.draft("m1", body = "Short!")
        val message = alice.proxy.mailMessage("m1")!!
        assertNotEquals(theirs, message.contentId.get())
        assertEquals(listOf("a.pdf"), alice.proxy.attachmentsOf("m1").map { it.fileName.get() })
        assertEquals(1L, message.attachmentCount.get())
    }

    /**
     * ⚠ A version naming other attachment files is not collected: a device still showing it may
     * copy it, and must find every file it names.
     */
    @Test
    fun aVersionWithOtherAttachmentsIsNotCollected() = runTest {
        val alice = MailTestWorld(backgroundScope).user("alice")
        alice.draft("m1", body = longText)
        val withoutFile = alice.proxy.mailMessage("m1")!!.contentId.get()
        alice.attach("m1", "a.pdf", ByteArray(10))
        val withFile = alice.proxy.mailMessage("m1")!!.contentId.get()

        alice.draft("m1", body = longText + "!")
        val versions = alice.proxy.attachmentRows().filter { it.messageId.get() == "m1" }.map { it.contentId.get() }.toSet()
        assertTrue(withoutFile in versions, "collected a version naming other attachment files")
        assertTrue(withFile !in versions, "a version naming the same files stayed")
    }

    /**
     * ⚠ A version with no body piece is not collected: a runtime with no file store (the web)
     * keeps such a version on a save, since it cannot mint one.
     */
    @Test
    fun aVersionWithNoBodyPieceIsNotCollected() = runTest {
        val alice = MailTestWorld(backgroundScope).user("alice")
        alice.draft("m1", body = "Short")
        alice.attach("m1", "a.pdf", ByteArray(10))
        val inline = alice.proxy.mailMessage("m1")!!.contentId.get()

        alice.draft("m1", body = longText)
        alice.draft("m1", body = longText + "!")
        val versions = alice.proxy.attachmentRows().filter { it.messageId.get() == "m1" }.map { it.contentId.get() }.toSet()
        assertTrue(inline in versions, "collected a version with no body piece")
        assertEquals(2, versions.size, "the body versions this device minted stayed")
    }

    /**
     * ⚠⚠ Sending a version another device minted sends a copy: that device may collect the version
     * it minted, and a sent message naming it would lose its body and attachments everywhere.
     */
    @Test
    fun sendingAVersionAnotherDeviceMinted_sendsACopyWithABodyOfItsOwn() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        alice.draft("m1", to = listOf(bob), body = longText)
        alice.attach("m1", "a.pdf", ByteArray(30) { 7 })
        val theirs = alice.proxy.mailMessage("m1")!!.contentId.get()
        val theirBody = alice.proxy.bodyPieceOf("m1")!!.blobId.get()
        alice.files.deleteFile(mintedMarkerOf(theirs))

        ok(alice.service().sendMailMessage("m1"), "send")
        val sent = alice.proxy.mailMessage("m1")!!
        assertNotEquals(theirs, sent.contentId.get(), "sent a version another device minted")
        val body = alice.proxy.bodyPieceOf("m1")!!
        assertNotEquals(theirBody, body.blobId.get(), "the copy names the other device's body bytes")
        assertContentEquals(longText.encodeToByteArray(), alice.bytesOf(body))
        assertEquals(listOf("a.pdf"), alice.proxy.attachmentsOf("m1").map { it.fileName.get() })
        assertNull(alice.files.readBytes(mintedMarkerOf(sent.contentId.get())), "a sent version's note stayed")
        assertEquals(1L, alice.sync().delivered.get())
    }

    /**
     * ⚠⚠ Changing the attachments of a version another device minted gives the body a blob of its
     * own: that device frees the body bytes of the versions it collects.
     */
    @Test
    fun attachingToAVersionAnotherDeviceMinted_givesTheBodyABlobOfItsOwn() = runTest {
        val alice = MailTestWorld(backgroundScope).user("alice")
        alice.draft("m1", body = longText)
        val theirs = alice.proxy.mailMessage("m1")!!.contentId.get()
        val theirBody = alice.proxy.bodyPieceOf("m1")!!.blobId.get()
        alice.files.deleteFile(mintedMarkerOf(theirs))

        alice.attach("m1", "a.pdf", ByteArray(10))
        val added = alice.proxy.bodyPieceOf("m1")!!
        assertNotEquals(theirBody, added.blobId.get(), "attaching kept the other device's body bytes")
        assertContentEquals(longText.encodeToByteArray(), alice.bytesOf(added))

        // Removing, too, once the version is another device's again.
        alice.files.deleteFile(mintedMarkerOf(alice.proxy.mailMessage("m1")!!.contentId.get()))
        ok(alice.service().removeMailAttachment("m1", alice.proxy.attachmentsOf("m1").single().attachmentId.get()), "remove")
        assertNotEquals(added.blobId.get(), alice.proxy.bodyPieceOf("m1")!!.blobId.get(), "removing kept the other device's body bytes")
        assertContentEquals(longText.encodeToByteArray(), alice.bytesOf(alice.proxy.bodyPieceOf("m1")!!))
    }

    /**
     * ⚠⚠ Without a file store (the web) a version with a body piece cannot be copied, so it is not
     * sent from there: the device that minted it may collect it. A draft with its body on the row
     * still is.
     */
    @Test
    fun withNoFileStore_aDraftWithABodyPieceIsNotSent() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice", fileStore = false)
        val bob = world.user("bob")
        world.introduce(alice, bob)
        val ctx = alice.proxy.sessionContext
        // As another device leaves it: a long body, its piece minted there.
        ctx.saveMailAttachmentRow(
            MailAttachmentValues(
                messageId = "m1", contentId = "c1", position = 0, kind = MailAttachment.Kind.BODY,
                blobId = "b1", fileName = "body.txt", mimeType = MailBodyFormat.TEXT, sizeBytes = longText.length.toLong(),
            )
        )
        ctx.saveData(
            MailMessage.create(
                ctx.context,
                MailMessageValues(
                    messageId = "m1", threadId = "m1", origin = MailOrigin.OWN, security = MailSecurity.LOCAL,
                    folder = MailFolder.DRAFTS, read = true, parties = listOf(MailParty.to(bob.fingerprint)),
                    subject = "Hello", body = MailBodyFormat.rowStartOf(longText), bodyFormat = MailBodyFormat.TEXT,
                    contentId = "c1", editedAtEpochMs = 1L,
                ),
            )
        )
        assertEquals(SendMailMessage.Params.MESSAGE_ID to InvalidParameter.Reasons.NOT_READY, reason(alice.service().sendMailMessage("m1")))
        assertTrue(alice.proxy.mailMessage("m1")!!.isUnsentDraft, "a refused send changed the draft")

        alice.draft("m2", to = listOf(bob), body = "Short")
        ok(alice.service().sendMailMessage("m2"), "send a short draft")
    }

    /** The device that minted a version carries its body bytes as they are: nothing is copied. */
    @Test
    fun attachingToAVersionThisDeviceMinted_keepsItsBodyBlob() = runTest {
        val alice = MailTestWorld(backgroundScope).user("alice")
        alice.draft("m1", body = longText)
        val blob = alice.proxy.bodyPieceOf("m1")!!.blobId.get()
        alice.attach("m1", "a.pdf", ByteArray(10))
        assertEquals(blob, alice.proxy.bodyPieceOf("m1")!!.blobId.get())
    }

    /**
     * Building on a version another device minted needs its body bytes here; without them the
     * write is refused and the draft is left as it was.
     */
    @Test
    fun withoutTheBodyBytes_aVersionAnotherDeviceMintedIsNeitherSentNorChanged() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        alice.draft("m1", to = listOf(bob), body = longText)
        val theirs = alice.proxy.mailMessage("m1")!!.contentId.get()
        alice.files.deleteFile(mintedMarkerOf(theirs))
        alice.files.deleteFile(MailAttachment.localPathOf(alice.proxy.bodyPieceOf("m1")!!.blobId.get()))

        assertEquals(SendMailMessage.Params.MESSAGE_ID to InvalidParameter.Reasons.NOT_READY, reason(alice.service().sendMailMessage("m1")))
        val result = alice.service().addMailAttachment("m1", "a.pdf", "application/pdf", ByteArray(10).toTByteArray(alice.proxy.tContext))
        assertEquals(AddMailAttachment.Params.MESSAGE_ID to InvalidParameter.Reasons.NOT_READY, reason(result))
        val draft = alice.proxy.mailMessage("m1")!!
        assertTrue(draft.isUnsentDraft)
        assertEquals(theirs, draft.contentId.get(), "a refused write changed the version")
        assertEquals(1, alice.proxy.attachmentRows().size)
    }

    /** Deleting a draft takes this device's notes of the versions it minted with it. */
    @Test
    fun deletingADraftForgetsTheVersionsItMinted() = runTest {
        val alice = MailTestWorld(backgroundScope).user("alice")
        alice.draft("m1", body = longText)
        val version = alice.proxy.mailMessage("m1")!!.contentId.get()
        assertNotNull(alice.files.readBytes(mintedMarkerOf(version)))

        ok(alice.service().deleteMailMessage("m1"), "delete")
        assertNull(alice.files.readBytes(mintedMarkerOf(version)))
    }

    @Test
    fun aBodyThatBecomesShortComesBackOntoTheRow() = runTest {
        val alice = MailTestWorld(backgroundScope).user("alice")
        alice.draft("m1", body = longText)
        alice.attach("m1", "a.pdf", ByteArray(10))

        alice.draft("m1", body = "Short now.")
        val message = alice.proxy.mailMessage("m1")!!
        assertEquals(MailBodyFormat.INLINE, message.bodyFormat.get())
        assertEquals("Short now.", message.body.get())
        assertNull(alice.proxy.bodyPieceOf("m1"))
        assertEquals(1, alice.proxy.attachmentsOf("m1").size, "the attachment was lost with the body")
        assertEquals(("Hello".length + "Short now.".length + 10).toLong(), message.sizeBytes.get())
    }

    @Test
    fun changingTheAttachmentsKeepsTheBody() = runTest {
        val alice = MailTestWorld(backgroundScope).user("alice")
        alice.draft("m1", body = "", html = "<p>Hello</p>")
        alice.attach("m1", "a.pdf", ByteArray(10))
        alice.attach("m1", "b.pdf", ByteArray(20))
        val piece = assertNotNull(alice.proxy.bodyPieceOf("m1"), "attaching a file dropped the body")
        assertContentEquals("<p>Hello</p>".encodeToByteArray(), alice.bytesOf(piece))

        ok(alice.service().removeMailAttachment("m1", alice.proxy.attachmentsOf("m1").first().attachmentId.get()), "remove")
        assertNotNull(alice.proxy.bodyPieceOf("m1"), "removing a file dropped the body")
        assertEquals(listOf("b.pdf"), alice.proxy.attachmentsOf("m1").map { it.fileName.get() })
    }

    @Test
    fun aBodyOverTheCapIsRefused() = runTest {
        val alice = MailTestWorld(backgroundScope).user("alice")
        val tooLong = "x".repeat(MailBodyFormat.MAX_BYTES.toInt() + 1)
        assertEquals(
            SaveMailDraft.Params.HTML_BODY to InvalidParameter.Reasons.OUT_OF_RANGE,
            reason(alice.service().saveMailDraft("m1", emptyList(), "s", "", htmlBody = tooLong)),
        )
        assertEquals(
            SaveMailDraft.Params.BODY to InvalidParameter.Reasons.OUT_OF_RANGE,
            reason(alice.service().saveMailDraft("m2", emptyList(), "s", tooLong)),
        )
        assertNull(alice.proxy.mailMessage("m1"))
    }

    // ---- between two users ------------------------------------------------------------------------

    @Test
    fun anHtmlMessageTravelsAsABodyPart_andArrivesWhole() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        val html = "<p>" + "Long letter. ".repeat(1_500) + "</p>"
        alice.draft("m1", to = listOf(bob), body = "", html = html)
        alice.attach("m1", "a.pdf", ByteArray(30) { 7 })
        ok(alice.service().sendMailMessage("m1"), "send")
        assertEquals(1L, alice.sync().delivered.get())

        bob.sync()
        val received = assertNotNull(bob.proxy.mailMessage(receivedMailMessageId(alice.fingerprint, "m1")))
        assertEquals(MailBodyFormat.HTML, received.bodyFormat.get())
        assertEquals(1L, received.attachmentCount.get())
        assertTrue(received.body.get().startsWith("Long letter."))
        val piece = assertNotNull(bob.proxy.bodyPieceOf(received.messageId.get()))
        assertContentEquals(html.encodeToByteArray(), bob.bytesOf(piece))
        assertEquals(1, bob.proxy.attachmentsOf(received.messageId.get()).size)
    }

    /** ⚠ A message without a body part goes in the older format, which a contact's older app reads. */
    @Test
    fun onlyAMessageWithABodyPartUsesTheNewerEnvelope() = runTest {
        val alice = MailTestWorld(backgroundScope).user("alice")
        alice.draft("plain", body = "Hi")
        alice.draft("rich", body = "", html = "<p>Hi</p>")

        assertEquals(ATTACHMENTS_ENVELOPE_VERSION, alice.proxy.mailMessage("plain")!!.toEnvelope().v)
        val rich = alice.proxy.mailMessage("rich")!!
        assertEquals(BODY_PART_ENVELOPE_VERSION, rich.toEnvelope(bodyPart = alice.proxy.bodyPieceOf("rich")).v)
    }

    // ---- deleting ---------------------------------------------------------------------------------

    @Test
    fun deletingForGoodTakesTheBodyPieceAndItsBytes() = runTest {
        val tombstones = RecordingTombstoneEmitter()
        val alice = MailTestWorld(backgroundScope).user("alice", tombstoneEmitter = tombstones)
        alice.draft("m1", body = longText)
        val piece = alice.proxy.bodyPieceOf("m1")!!
        val path = MailAttachment.localPathOf(piece.blobId.get())
        assertNotNull(alice.files.readBytes(path))

        ok(alice.service().deleteMailMessage("m1"), "delete")
        assertTrue(alice.proxy.attachmentRows().isEmpty())
        assertNull(alice.files.readBytes(path))
        assertTrue(tombstones.emitted.any { it.second == MailAttachment.ID }, "the body piece left no tombstone")
    }

    // ---- the content plane ------------------------------------------------------------------------

    @Test
    fun attachingPublishesTheFile_andEveryRowNamingItDeclaresItsEdge() = runTest {
        val (holder, plane) = recordingEmitterHolder()
        val alice = MailTestWorld(backgroundScope).user("alice", blockEmitterHolder = holder)
        alice.draft("m1")
        alice.attach("m1", "a.pdf", ByteArray(10))
        val blob = alice.proxy.attachmentsOf("m1").single().blobId.get()
        assertEquals(listOf(Triple(MailAttachment.Bytes.id, MailAttachment.localPathOf(blob), blob)), plane.published)

        // A second file is a new version: its rows, the first file's carried one among them, each
        // declare their edge. ⚠ The first file's bytes are not uploaded again: the content plane
        // finds them there and only records the new row (`ensureContentOnRelay`).
        plane.holders.clear()
        alice.attach("m1", "b.pdf", ByteArray(20))
        val rows = alice.proxy.attachmentsOf("m1")
        assertEquals(rows.map { it.attachmentId.get() }.toSet(), plane.holders.toSet())
        assertEquals(blob, rows[0].blobId.get(), "set up: the first file should be carried, not copied")
    }

    /** ⚠ A draft's body reaches the user's other devices with or without a mail server. */
    @Test
    fun syncPublishesTheBody_evenWithNoMailServer() = runTest {
        val (holder, plane) = recordingEmitterHolder()
        val alice = MailTestWorld(backgroundScope).user("alice", blockEmitterHolder = holder)
        alice.draft("m1", body = longText)
        assertEquals(emptyList(), plane.published, "an autosave published")

        // `SyncMail` runs this before it looks for a mail server.
        alice.proxy.sessionContext.publishMailContent(alicesComponents(holder, alice))
        val body = alice.proxy.bodyPieceOf("m1")!!
        assertEquals(listOf(body.blobId.get()), plane.published.map { it.third })
    }

    /** Closing the composer publishes that draft's body now, and no other draft's. */
    @Test
    fun publishingADraftPublishesItsBodyOnly_once() = runTest {
        val (holder, plane) = recordingEmitterHolder()
        val alice = MailTestWorld(backgroundScope).user("alice", blockEmitterHolder = holder)
        alice.draft("m1", body = longText)
        alice.draft("m2", body = longText)
        assertEquals(emptyList(), plane.published, "an autosave published")

        ok(alice.service().publishMailDraft("m1"), "publishMailDraft")
        assertEquals(listOf(alice.proxy.bodyPieceOf("m1")!!.blobId.get()), plane.published.map { it.third })

        ok(alice.service().publishMailDraft("m1"), "again")
        assertEquals(1, plane.published.size, "published twice")
    }

    private fun alicesComponents(holder: org.tenshu.sync.common.SyncBlockEmitterHolder, user: MailTestUser) = MailProxyComponents(
        nowEpochMs = { user.clock.nowEpochMs },
        attachments = MailAttachmentStore(fileDatabase = user.files),
        blockEmitterHolder = holder,
    )

    /** A row's content slot is what the relay keeps the bytes alive by: every save sets it. */
    @Test
    fun everyPieceRowDeclaresItsContent() = runTest {
        val alice = MailTestWorld(backgroundScope).user("alice")
        alice.draft("m1", body = longText)
        alice.attach("m1", "a.pdf", ByteArray(10))
        val ctx = alice.proxy.sessionContext
        for (row in alice.proxy.attachmentRows()) {
            val entity = ctx.database.getData(
                org.tenshu.core.entity.DataId.StringDataId.create(ctx.context, MailAttachment.ID, row.attachmentId.get()),
                asEntity = true,
            )
            val ref = (ctx.resolveProperty(assertNotNull(entity), org.tenshu.core.schema.propertyRef(MailAttachment.ContentRef.id))
                as? org.tenshu.core.TString)?.get()
            assertEquals(row.blobId.get(), ref, "row ${row.attachmentId.get()} declares no content")
        }
    }

    /**
     * ⚠ A body format a newer client wrote: this version cannot tell where the body is, so it
     * neither sends the row's start as the message nor writes a version without the body.
     */
    @Test
    fun aDraftInABodyFormatThisVersionDoesNotKnow_isNeitherSentNorRewritten() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        alice.draft("m1", to = listOf(bob), body = "Hello")
        val ctx = alice.proxy.sessionContext
        val stored = alice.proxy.mailMessage("m1")!!
        ctx.saveData(MailMessage.create(ctx.context, stored.values().copy(bodyFormat = "text/enriched", contentId = "c-newer")))

        assertTrue(alice.service().sendMailMessage("m1") is TResult.Failure<*>, "sent a body it cannot read")
        assertTrue(alice.service().addMailAttachment("m1", "a.txt", "text/plain", ByteArray(3).toTByteArray(ctx.context)) is TResult.Failure<*>)
        assertEquals("text/enriched", alice.proxy.mailMessage("m1")!!.bodyFormat.get())
        assertEquals("c-newer", alice.proxy.mailMessage("m1")!!.contentId.get())
    }

    @Test
    fun theSyncResultStillCountsAFetchedBodyPart() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        alice.draft("m1", to = listOf(bob), body = longText)
        ok(alice.service().sendMailMessage("m1"), "send")
        alice.sync()
        assertEquals(1L, bob.sync().attachmentsFetched.get())
        val received = bob.proxy.mailMessage(receivedMailMessageId(alice.fingerprint, "m1"))!!
        assertEquals(MailBodyFormat.TEXT, received.bodyFormat.get())
        assertEquals(longText.take(MailBodyFormat.INLINE_MAX_CHARS), received.body.get())
    }
}
