package org.tenshu.mail.proxy

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.tenshu.core.InvalidParameter
import org.tenshu.core.TByteArray
import org.tenshu.core.TResult
import org.tenshu.core.entity.DataId
import org.tenshu.core.toTByteArray
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailBodyFormat
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailLabel
import org.tenshu.mail.MailLabelEntry
import org.tenshu.mail.MailOrigin
import org.tenshu.mail.MailParty
import org.tenshu.mail.MailSecurity
import org.tenshu.mail.MailService
import org.tenshu.mail.common.importedDraftContentId
import org.tenshu.mail.common.importedMailContentId
import org.tenshu.mail.common.importedMailMessageId
import org.tenshu.mail.getMailAttachmentData
import org.tenshu.mail.importMailMessage
import org.tenshu.mail.isUnsentDraft
import org.tenshu.mail.proxy.impl.completePiecesOf
import org.tenshu.mail.proxy.impl.mailLabelRows
import org.tenshu.mail.proxy.impl.mintedMarkerOf
import org.tenshu.mail.saveMailDraft
import org.tenshu.mail.sendMailMessage
import org.tenshu.mail.syncMail
import org.tenshu.mail.test.MailTestUser
import org.tenshu.mail.test.MailTestWorld
import org.tenshu.mail.test.attachmentRows
import org.tenshu.mail.test.attachmentsOf
import org.tenshu.mail.test.bodyPieceOf
import org.tenshu.mail.test.environmentFor
import org.tenshu.mail.test.mailMessage
import org.tenshu.mail.test.mailMessages
import org.tenshu.mail.test.recordingEmitterHolder
import org.tenshu.mail.test.sourcePieceOf
import org.tenshu.mail.values

/**
 * Gmail's drafts, imported from Takeout as the user's unsent drafts
 * (`mail-private-email-service.md` §3.9 *Importing mail*, §3.8 for the versions).
 */
class MailImportDraftTest {

    private suspend fun MailTestUser.service(): MailService = environmentFor(proxy).getService(MailService.ID)

    private suspend fun MailTestUser.importOk(raw: ByteArray, gmailLabels: Boolean = false): String {
        val result = service().importMailMessage(raw.toTByteArray(proxy.tContext), null, gmailLabels)
        assertTrue(result is TResult.Success<*>, "$name: importMailMessage failed: $result")
        return importedMailMessageId(raw)
    }

    private fun mail(vararg lines: String): ByteArray = lines.joinToString("\r\n").encodeToByteArray()

    /** A Takeout message: its two fields first, where Takeout writes them and the reader trusts them. */
    private fun takeout(labels: String, vararg rest: String): ByteArray =
        mail("X-GM-THRID: 1790000000000000001", "X-Gmail-Labels: $labels", *rest)

    /** A draft as Gmail exports one: plain and HTML alternatives, an attachment, every recipient role. */
    private fun gmailDraft(labels: String = "Drafts,Opened") = takeout(
        labels,
        "From: Ana <ana@example.org>",
        "To: Bob <bob@x.example>",
        "Cc: cat@x.example",
        "Bcc: dan@x.example",
        "Subject: Plans for Friday",
        "Date: 1 Dec 2026 09:00:00 +0100",
        "Message-ID: <draft-1@mail.example>",
        "Content-Type: multipart/mixed; boundary=outer",
        "",
        "--outer",
        "Content-Type: multipart/alternative; boundary=alt",
        "",
        "--alt",
        "Content-Type: text/plain; charset=utf-8",
        "",
        "Shall we meet at noon?",
        "--alt",
        "Content-Type: text/html; charset=utf-8",
        "",
        "<p>Shall we meet at <b>noon</b>?</p>",
        "--alt--",
        "--outer",
        "Content-Type: text/plain",
        "Content-Disposition: attachment; filename=\"map.txt\"",
        "",
        "north",
        "--outer--",
    )

    private val longText = "word ".repeat(MailBodyFormat.INLINE_MAX_CHARS)

    private fun longDraft() = takeout("Drafts", "To: bob@x.example", "Subject: Long", "Message-ID: <long@mail.example>", "", longText)

    private fun MailTestUser.isMinted(contentId: String) = files.fileSize(mintedMarkerOf(contentId)) != null

    private fun MailTestUser.versionsOf(messageId: String): Set<String> =
        proxy.attachmentRows().filter { it.messageId.get() == messageId }.map { it.contentId.get() }.toSet()

    private fun MailTestUser.starEntry(messageId: String): MailLabelEntry? =
        proxy.sessionContext.database.getData(
            DataId.StringDataId.create(proxy.sessionContext.context, MailLabelEntry.ID, MailLabelEntry.keyOf(messageId, MailLabel.STARRED))
        ) as? MailLabelEntry

    private suspend fun MailTestUser.bytesOf(piece: MailAttachment): ByteArray? {
        val result = service().getMailAttachmentData(piece.attachmentId.get())
        assertTrue(result is TResult.Success<*>, "$name: getMailAttachmentData failed: $result")
        return (result.value as? TByteArray)?.get()
    }

    /**
     * ⚠⚠ A Takeout draft is the user's unsent draft, in Drafts: read, with its recipients and no
     * sender, its plain text as the body the composer edits, its attachments as the version's
     * pieces, and everything else an import keeps (the derived ids, the source, the star).
     */
    @Test
    fun aTakeoutDraftImportsAsAnEditableUnsentDraftInDrafts() = runTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        ana.clock.nowEpochMs = 1_800_000_000_000L
        val id = ana.importOk(gmailDraft("Drafts,Starred,Unread"))

        val row = assertNotNull(ana.proxy.mailMessage(id))
        val values = row.values()
        assertTrue(row.isUnsentDraft, "not an unsent draft")
        assertEquals(MailOrigin.OWN, values.origin)
        assertEquals(MailFolder.DRAFTS, values.folder)
        assertEquals(MailSecurity.IMPORTED, values.security, "an import gained trust")
        assertEquals(0L, values.sentAtEpochMs)
        assertEquals(0L, values.receivedAtEpochMs, "a draft was received")
        assertEquals(1_796_112_000_000L, values.editedAtEpochMs, "a draft lists by when it was written")
        assertTrue(values.read, "a draft counts as unread")
        assertEquals(
            listOf(
                MailParty(role = MailParty.Role.TO, address = "bob@x.example", displayName = "Bob"),
                MailParty(role = MailParty.Role.CC, address = "cat@x.example"),
                MailParty(role = MailParty.Role.BCC, address = "dan@x.example"),
            ),
            values.parties,
        )
        assertEquals("Plans for Friday", values.subject)
        assertEquals(MailBodyFormat.INLINE, values.bodyFormat, "the composer cannot edit an HTML body")
        assertEquals("Shall we meet at noon?", values.body)
        assertNull(ana.proxy.bodyPieceOf(id))

        val contentId = importedDraftContentId(id)
        assertEquals(contentId, values.contentId)
        // ⚠⚠ Never a received reading's ids: another build reads the same file as received mail,
        // with other bytes under them.
        assertNotEquals(importedMailContentId(id), contentId, "the draft shares its ids with a received reading")
        assertTrue(ana.isMinted(contentId), "the importing device does not count the version as its own")
        val attachment = ana.proxy.attachmentsOf(id).single()
        assertEquals("map.txt", attachment.fileName.get())
        assertContentEquals("north".encodeToByteArray(), ana.bytesOf(attachment))
        assertEquals(1L, values.attachmentCount)
        assertNotNull(ana.proxy.sessionContext.completePiecesOf(row), "the composer cannot open it whole")
        assertNotNull(ana.proxy.sourcePieceOf(id), "the draft lost its source")
        assertNotNull(ana.starEntry(id), "the draft lost its star")

        // In German, and with only an HTML body, read as text.
        val german = ana.importOk(takeout("Entwürfe", "To: bob@x.example", "Content-Type: text/html", "", "<p>Hallo <b>Bob</b></p>"))
        val germanRow = ana.proxy.mailMessage(german)!!
        assertTrue(germanRow.isUnsentDraft)
        assertEquals(MailFolder.DRAFTS, germanRow.values().folder)
        assertEquals(MailBodyFormat.INLINE, germanRow.values().bodyFormat)
        assertEquals("Hallo Bob", germanRow.values().body)

        // A long one has its text as the body piece, whole on this device.
        val long = ana.importOk(longDraft())
        assertEquals(MailBodyFormat.TEXT, ana.proxy.mailMessage(long)!!.values().bodyFormat)
        assertContentEquals(longText.encodeToByteArray(), ana.bytesOf(assertNotNull(ana.proxy.bodyPieceOf(long))))
    }

    /**
     * An imported draft is edited and sent as any draft is. ⚠ Its recipients are internet
     * addresses, which M0 cannot send to, so it is refused, unchanged, until the user names a
     * contact.
     */
    @Test
    fun anImportedDraftCanBeEditedAndSent() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana")
        val bob = world.user("bob")
        world.introduce(ana, bob)
        val id = ana.importOk(gmailDraft())

        val refused = ana.service().sendMailMessage(id)
        assertTrue(refused is TResult.Failure<*>, "sent to internet addresses: $refused")
        val error = refused.error
        assertTrue(error is InvalidParameter)
        assertEquals(InvalidParameter.Reasons.OUT_OF_RANGE, error.reason.get())
        assertTrue(ana.proxy.mailMessage(id)!!.isUnsentDraft, "a refused send changed the draft")

        ana.clock.nowEpochMs += 60_000L
        assertTrue(ana.service().saveMailDraft(id, listOf(MailParty.to(bob.fingerprint)), "Plans for Friday", "Shall we meet at one?") is TResult.Success<*>)
        val edited = ana.proxy.mailMessage(id)!!
        assertTrue(edited.isUnsentDraft)
        assertEquals("Shall we meet at one?", edited.body.get())
        assertEquals(listOf("map.txt"), ana.proxy.attachmentsOf(id).map { it.fileName.get() }, "the edit lost the attachment")

        assertTrue(ana.service().sendMailMessage(id) is TResult.Success<*>, "the edited draft was not sent")
        val sent = ana.proxy.mailMessage(id)!!
        assertTrue(!sent.isUnsentDraft)
        assertEquals(MailFolder.SENT, sent.values().folder)
        assertTrue(ana.service().syncMail() is TResult.Success<*>)
        assertTrue(bob.service().syncMail() is TResult.Success<*>)
        val received = bob.proxy.mailMessages().single()
        assertEquals("Plans for Friday", received.subject.get())
        assertEquals("Shall we meet at one?", received.body.get())
        assertEquals(listOf("map.txt"), bob.proxy.attachmentsOf(received.messageId.get()).map { it.fileName.get() })
    }

    /**
     * ⚠⚠ §3.8 holds for an imported draft: the importing device minted its version, so it keeps
     * it; another device copies it before building on it.
     */
    @Test
    fun theImportingDeviceKeepsTheVersion_anotherDeviceCopiesIt() = runTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        val id = ana.importOk(gmailDraft())
        val imported = importedDraftContentId(id)

        ana.clock.nowEpochMs += 60_000L
        assertTrue(ana.service().saveMailDraft(id, emptyList(), "Plans", "Noon?") is TResult.Success<*>)
        assertEquals(imported, ana.proxy.mailMessage(id)!!.contentId.get(), "the importing device copied its own version")

        // As on another device of the user's, which received the version by sync.
        ana.files.deleteFile(mintedMarkerOf(imported))
        ana.clock.nowEpochMs += 60_000L
        assertTrue(ana.service().saveMailDraft(id, emptyList(), "Plans", "Noon!") is TResult.Success<*>)
        val copy = ana.proxy.mailMessage(id)!!.contentId.get()
        assertNotEquals(imported, copy, "kept a version another device minted")
        assertEquals(listOf("map.txt"), ana.proxy.attachmentsOf(id).map { it.fileName.get() })
        assertTrue(imported in ana.versionsOf(id), "collected a version another device minted")
    }

    /** ⚠⚠ Sending a long imported draft from another device sends a copy with a body of its own. */
    @Test
    fun anotherDeviceSendsACopyOfAnImportedDraft() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana")
        val bob = world.user("bob")
        world.introduce(ana, bob)
        val id = ana.importOk(longDraft())
        val imported = importedDraftContentId(id)
        ana.clock.nowEpochMs += 60_000L
        // The importing device names a contact, keeping the version it minted.
        assertTrue(ana.service().saveMailDraft(id, listOf(MailParty.to(bob.fingerprint)), "Long", longText) is TResult.Success<*>)
        assertEquals(imported, ana.proxy.mailMessage(id)!!.contentId.get())
        val importedBody = ana.proxy.bodyPieceOf(id)!!.blobId.get()

        ana.files.deleteFile(mintedMarkerOf(imported))
        assertTrue(ana.service().sendMailMessage(id) is TResult.Success<*>)
        val sent = ana.proxy.mailMessage(id)!!
        assertNotEquals(imported, sent.contentId.get(), "sent a version another device minted")
        assertNotEquals(importedBody, ana.proxy.bodyPieceOf(id)!!.blobId.get(), "the copy names the minting device's body")
    }

    /**
     * ⚠⚠ Autosave on the importing device collects the versions it minted by saving, and keeps
     * the imported one: a second device that imported the same file minted it too.
     */
    @Test
    fun autosaveCollectsItsOwnVersions_butNeverTheImportedOne() = runTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        val id = ana.importOk(longDraft())
        val imported = importedDraftContentId(id)

        for (n in 1..4) {
            ana.clock.nowEpochMs += 1_000L
            assertTrue(ana.service().saveMailDraft(id, emptyList(), "Long", longText + n) is TResult.Success<*>)
        }
        val current = ana.proxy.mailMessage(id)!!.contentId.get()
        assertEquals(setOf(imported, current), ana.versionsOf(id), "superseded versions stayed, or the imported one went")
        assertTrue(ana.proxy.attachmentRows().any { it.contentId.get() == imported && it.kind.get() == MailAttachment.Kind.SOURCE }, "the source went")
        assertContentEquals((longText + 4).encodeToByteArray(), ana.bytesOf(ana.proxy.bodyPieceOf(id)!!))
    }

    /** ⚠⚠ Importing a draft again writes nothing: not over the user's edit, and nothing published. */
    @Test
    fun importingADraftTwiceWritesNothing() = runTest {
        val (holder, plane) = recordingEmitterHolder()
        val ana = MailTestWorld(backgroundScope).user("ana", blockEmitterHolder = holder)
        val draft = gmailDraft()
        val id = ana.importOk(draft)
        ana.clock.nowEpochMs += 60_000L
        assertTrue(ana.service().saveMailDraft(id, emptyList(), "Mine now", "Edited") is TResult.Success<*>)
        val rows = ana.proxy.attachmentRows().map { it.values() }
        val message = ana.proxy.mailMessage(id)!!.values()
        val published = plane.published.toList()

        ana.clock.nowEpochMs += 60_000L
        ana.importOk(draft)
        assertEquals(message, ana.proxy.mailMessage(id)!!.values())
        assertEquals(rows, ana.proxy.attachmentRows().map { it.values() })
        assertEquals(published, plane.published)
        assertEquals(1, ana.proxy.mailMessages().size)
    }

    /**
     * Mail that is not a draft imports as before. ⚠ A message Gmail also put in Sent was sent, and
     * one in Trash or Spam goes to Trash; a draft label is never one of the user's own labels.
     */
    @Test
    fun mailThatIsNotADraftIsUnchanged() = runTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        fun at(id: String) = ana.proxy.mailMessage(id)!!.values().let { Triple(it.origin, it.folder, it.sentAtEpochMs > 0L) }

        val received = ana.importOk(gmailDraft("Inbox,Opened"))
        assertEquals(Triple(MailOrigin.RECEIVED, MailFolder.ARCHIVE, true), at(received))
        assertEquals(MailBodyFormat.HTML, ana.proxy.mailMessage(received)!!.values().bodyFormat, "received HTML mail lost its HTML")
        assertTrue(ana.proxy.mailMessage(received)!!.values().parties.any { it.role == MailParty.Role.FROM })
        assertEquals(false, ana.isMinted(importedMailContentId(received)), "received mail was minted as a draft")

        assertEquals(Triple(MailOrigin.OWN, MailFolder.SENT, true), at(ana.importOk(takeout("Sent,Drafts", "Message-ID: <s@x>", "", "s"))))
        assertEquals(Triple(MailOrigin.RECEIVED, MailFolder.TRASH, true), at(ana.importOk(takeout("Trash,Drafts", "Message-ID: <t@x>", "", "t"))))
        // A sender's own label lower down makes nothing a draft.
        val forged = ana.importOk(mail("Received: from mx.example", "X-Gmail-Labels: Drafts", "To: ana@example.org", "", "f"))
        assertEquals(Triple(MailOrigin.RECEIVED, MailFolder.ARCHIVE, true), at(forged))

        // In an English export, another language's Drafts is not made a label of the user's.
        val labelled = ana.importOk(takeout("Opened,Entwürfe,Trips", "Message-ID: <l@x>", "", "l"), gmailLabels = true)
        assertTrue(ana.proxy.mailMessage(labelled)!!.isUnsentDraft)
        assertEquals(listOf("Trips"), ana.proxy.sessionContext.mailLabelRows().map { it.name.get() })
    }
}
