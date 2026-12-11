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
import org.tenshu.mail.proxy.impl.publishMailContent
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
    fun attachingPublishesTheFileToTheContentPlane_once() = runTest {
        val (holder, plane) = recordingEmitterHolder()
        val alice = MailTestWorld(backgroundScope).user("alice", blockEmitterHolder = holder)
        alice.draft("m1")
        alice.attach("m1", "a.pdf", ByteArray(10))
        val blob = alice.proxy.attachmentsOf("m1").single().blobId.get()
        assertEquals(listOf(Triple(MailAttachment.Bytes.id, MailAttachment.localPathOf(blob), blob)), plane.published)

        // A second file publishes the second one only; the first is not sent again.
        alice.attach("m1", "b.pdf", ByteArray(20))
        assertEquals(2, plane.published.size)
        assertEquals(alice.proxy.attachmentsOf("m1")[1].blobId.get(), plane.published.last().third)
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
