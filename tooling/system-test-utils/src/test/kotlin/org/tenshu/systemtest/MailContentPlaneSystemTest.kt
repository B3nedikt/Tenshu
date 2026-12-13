package org.tenshu.systemtest

import kotlinx.coroutines.runBlocking
import org.tenshu.core.TByteArray
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.relation.relationReference
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.toTByteArray
import org.tenshu.mail.ContentRef
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailAttachmentValues
import org.tenshu.mail.MailBodyFormat
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailMessageValues
import org.tenshu.mail.MailOrigin
import org.tenshu.mail.MailParty
import org.tenshu.mail.MailSecurity
import org.tenshu.mail.addMailAttachment
import org.tenshu.mail.client.mailService
import org.tenshu.mail.getMailAttachmentData
import org.tenshu.mail.saveMailDraft
import org.tenshu.mail.isBody
import org.tenshu.mail.publishMailDraft
import org.tenshu.mail.syncMail
import org.tenshu.sync.approvePairingRequest
import org.tenshu.sync.client.syncService
import org.tenshu.sync.getPairingStatus
import org.tenshu.sync.getPendingPairingRequests
import org.tenshu.sync.initiatePairing
import org.tenshu.sync.startPairing
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * **Mail bodies and attachments on the realm's content plane, through real sync**
 * (`docs/proposals/mail-private-email-service.md` §3.8).
 *
 * A system test has no mail server and no share plane, so the only way bytes can reach a second
 * device here is the content plane: a device that holds the bytes publishes them, and a device
 * with the row and not the bytes pulls them on demand (`GetMailAttachmentData`). That is exactly
 * the path a device takes once the transit share has expired, or for a draft, which never had one.
 */
class MailContentPlaneSystemTest {

    /** The phone attaches a file to a draft; the tablet opens the draft and gets the file. */
    @Test
    fun aDraftsAttachmentReachesTheUsersOtherDevice() = devices("phone", "tablet") { (phone, tablet) ->
        val file = ByteArray(40 * 1024) { (it % 253).toByte() }
        phone.mail.saveMailDraft(DRAFT, recipients = emptyList(), subject = "Report", body = "Attached.").orFail("saveMailDraft")
        phone.mail.addMailAttachment(DRAFT, "report.pdf", "application/pdf", file.toTByteArray(phone.sessionContext.context))
            .orFail("addMailAttachment")

        val row = syncUntilRowOn(tablet) { attachmentRowsOn(it).singleOrNull { piece -> piece.fileName.get() == "report.pdf" } }
        assertNull(tablet.fileDatabase.readBytes(MailAttachment.localPathOf(row.blobId.get())), "the bytes were pushed, not pulled")

        assertContentEquals(file, pullOn(tablet, row.attachmentId.get()))
    }

    /**
     * A long draft's body is off the row; an autosave publishes nothing. Closing the composer
     * publishes it (`PublishMailDraft`), so the tablet can open the draft with no `SyncMail` run.
     */
    @Test
    fun aClosedDraftsWholeBodyReachesTheUsersOtherDevice() = devices("phone", "tablet") { (phone, tablet) ->
        val body = buildString { repeat(2_000) { append("Line $it of a long draft.\n") } }
        phone.mail.saveMailDraft(DRAFT, recipients = emptyList(), subject = "Long", body = body).orFail("saveMailDraft")

        val row = syncUntilRowOn(tablet) { attachmentRowsOn(it).singleOrNull { piece -> piece.isBody } }
        system.sync(phone, tablet)
        assertNull(pulledOnce(tablet, row.attachmentId.get()), "the body was published before the composer closed")

        phone.mail.publishMailDraft(DRAFT).orFail("publishMailDraft")
        assertEquals(body, pullOn(tablet, row.attachmentId.get()).decodeToString())
    }

    /**
     * ⚠⚠ The device added after the transit window. The phone collected a message and fetched its
     * attachment while the share was live; the share has since gone (the rows say so). A laptop
     * paired **afterwards** gets the rows by sync and the bytes from the realm's own copy, which
     * the phone published: `SyncMail` publishes with no mail server configured.
     */
    @Test
    fun aDeviceAddedAfterTheTransitShareExpiredStillGetsTheAttachmentAndTheBody() = devices("phone") { (phone) ->
        val file = ByteArray(12 * 1024) { (it * 7 % 256).toByte() }
        val html = "<p>" + "A long letter. ".repeat(800) + "</p>"
        aCollectedMessageWithAnExpiredShare(on = phone, file = file, html = html)
        phone.mail.syncMail().orFail("syncMail")

        val laptop = system.client("laptop", TestClientRole.JoiningDevice).also { join(phone, it, "laptop") }
        val attachment = syncUntilRowOn(laptop) { attachmentRowsOn(it).singleOrNull { piece -> piece.fileName.get() == "a.bin" } }
        assertTrue(attachment.unavailable.get(), "sanity: the transit copy is gone")
        val body = syncUntilRowOn(laptop) { attachmentRowsOn(it).singleOrNull { piece -> piece.kind.get() == MailAttachment.Kind.BODY } }

        assertContentEquals(file, pullOn(laptop, attachment.attachmentId.get()))
        assertContentEquals(html.encodeToByteArray(), pullOn(laptop, body.attachmentId.get()))
        val message = assertNotNull(laptop.sessionContext.database.getData(messageDataId(laptop, RECEIVED)) as? MailMessage)
        assertEquals(MailBodyFormat.HTML, message.bodyFormat.get())
    }

    // ── what a collecting device writes ─────────────────────────────────────

    /**
     * What `MailCollector` and `MailAttachmentTransfer` leave on the device that collected a
     * message with an HTML body and one attachment, fetched both, and later found the share gone:
     * the piece rows (marked unavailable), the bytes in its file store, and the message row.
     * Written directly because a system test has no mail server.
     */
    private fun aCollectedMessageWithAnExpiredShare(on: TestClient, file: ByteArray, html: String) {
        val ctx = on.sessionContext
        val contentId = "c0ffee00"
        fun piece(values: MailAttachmentValues, bytes: ByteArray) {
            on.fileDatabase.writeRawByteArray(MailAttachment.localPathOf(values.blobId), bytes)
            // ⚠ With its content slot, as `saveMailAttachmentRow` writes it.
            ctx.saveData(
                Entity.create<MailAttachment>(context = ctx.context, composite = MailAttachment.create(ctx.context, values)) {
                    set(MailAttachment.ContentRef, values.blobId)
                }
            )
        }
        val shared = MailAttachmentValues(
            messageId = RECEIVED, contentId = contentId, position = 0, blobId = "", fileName = "", sizeBytes = 0L,
            shareId = "gone", shareKey = "k".repeat(43), shareExpiresAtEpochMs = 1L, unavailable = true,
        )
        piece(shared.copy(blobId = "$contentId-0", fileName = "a.bin", sizeBytes = file.size.toLong()), file)
        val htmlBytes = html.encodeToByteArray()
        piece(
            shared.copy(
                kind = MailAttachment.Kind.BODY, blobId = "$contentId-body", fileName = "body.html",
                mimeType = MailBodyFormat.HTML, sizeBytes = htmlBytes.size.toLong(),
            ),
            htmlBytes,
        )
        ctx.saveData(
            MailMessage.create(
                ctx.context,
                MailMessageValues(
                    messageId = RECEIVED, threadId = RECEIVED, origin = MailOrigin.RECEIVED,
                    parties = listOf(MailParty(role = MailParty.Role.FROM, fingerprint = "c0ffee")),
                    subject = "Letter", preview = "A long letter.", body = "A long letter.",
                    bodyFormat = MailBodyFormat.HTML, contentId = contentId, attachmentCount = 1L,
                    sizeBytes = file.size + htmlBytes.size + 20L, security = MailSecurity.CONTACT_SEALED,
                    editedAtEpochMs = 1_700_000_000_000L, sentAtEpochMs = 1_700_000_000_000L,
                    receivedAtEpochMs = 1_700_000_100_000L, folder = MailFolder.INBOX,
                ),
            )
        )
    }

    // ── harness ─────────────────────────────────────────────────────────────

    private lateinit var system: TestSystem

    private fun devices(vararg names: String, block: suspend (List<TestClient>) -> Unit) = runBlocking {
        val system = TestSystem.builder().stepped().build()
        try {
            this@MailContentPlaneSystemTest.system = system
            val host = system.client(names.first(), TestClientRole.RealmHost)
            host.bootstrapAsHost(deviceName = names.first()).valueOrFail("bootstrapAsHost")
            val joiners = names.drop(1).map { name ->
                system.client(name, TestClientRole.JoiningDevice).also { join(host, it, name) }
            }
            block(listOf(host) + joiners)
        } finally {
            system.shutdown()
        }
    }

    private suspend fun join(host: TestClient, joiner: TestClient, name: String) {
        host.tenshuClient.syncService.startPairing().valueOrFail("startPairing")
        val uri = PairingUri.parse(assertNotNull(host.syncManager.getPairingString(), "no pairing string on the host"))
        joiner.tenshuClient.syncService.initiatePairing(
            ownerId = uri.ownerId,
            pairingSecret = uri.secret,
            deviceName = name,
            otherDevicePublicKey = uri.hostPairingPublicKey,
        ).valueOrFail("initiatePairing")
        val request = host.tenshuClient.syncService.getPendingPairingRequests()
            .valueOrFail("getPendingPairingRequests")!!.toList().single()
        host.tenshuClient.syncService.approvePairingRequest(request.deviceId.get()).valueOrFail("approvePairingRequest")
        system.syncUntil("$name is paired", devices = listOf(host, joiner)) {
            val status = joiner.tenshuClient.syncService.getPairingStatus(
                pairingSecret = uri.secret,
                otherDevicePublicKey = uri.hostPairingPublicKey,
            )
            status is TResult.Success && status.value?.get() == true
        }
    }

    private val TestClient.mail get() = tenshuClient.mailService

    private fun attachmentRowsOn(client: TestClient): List<MailAttachment> =
        client.sessionContext.database.getArrayData(
            client.sessionContext.relationReference(org.tenshu.mail.MailService.Relations.ATTACHMENTS)
        )?.toList().orEmpty().filterIsInstance<MailAttachment>()

    private suspend fun <T : Any> syncUntilRowOn(client: TestClient, find: (TestClient) -> T?): T {
        var found: T? = null
        system.syncUntil("[${client.deviceId}] holds the row") { find(client).also { found = it } != null }
        return found!!
    }

    /**
     * The bytes through `GetMailAttachmentData`, asked again each round until they arrive: the
     * publishing device's manifest may reach the relay a round after its rows did.
     */
    private suspend fun pullOn(client: TestClient, attachmentId: String): ByteArray {
        var bytes: ByteArray? = null
        system.syncUntil("[${client.deviceId}] pulled $attachmentId from the content plane") {
            val result = client.mail.getMailAttachmentData(attachmentId)
            bytes = ((result as? TResult.Success<*>)?.value as? TByteArray)?.get()
            bytes != null
        }
        return bytes!!
    }

    private suspend fun pulledOnce(client: TestClient, attachmentId: String): ByteArray? =
        ((client.mail.getMailAttachmentData(attachmentId) as? TResult.Success<*>)?.value as? TByteArray)?.get()

    private fun messageDataId(client: TestClient, messageId: String): DataId =
        DataId.StringDataId.create(context = client.sessionContext.context, type = MailMessage.ID, keyValue = messageId)

    private fun TResult<*>.orFail(what: String) {
        assertTrue(this is TResult.Success<*>, "$what failed: $this")
    }

    private companion object {
        const val DRAFT = "draft-1"
        const val RECEIVED = "received-1"
    }
}
