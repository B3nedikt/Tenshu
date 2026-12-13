package org.tenshu.systemtest

import kotlinx.coroutines.runBlocking
import org.tenshu.core.TByteArray
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.relation.relationReference
import org.tenshu.core.entity.DataId
import org.tenshu.core.toTByteArray
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailBodyFormat
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailMessageValues
import org.tenshu.mail.client.mailService
import org.tenshu.mail.common.importedDraftContentId
import org.tenshu.mail.common.importedMailMessageId
import org.tenshu.mail.deleteMailMessage
import org.tenshu.mail.getMailAttachmentData
import org.tenshu.mail.importMailMessage
import org.tenshu.mail.isBody
import org.tenshu.mail.isSource
import org.tenshu.mail.saveMailDraft
import org.tenshu.mail.syncMail
import org.tenshu.mail.values
import org.tenshu.sync.approvePairingRequest
import org.tenshu.sync.client.syncService
import org.tenshu.sync.getPairingStatus
import org.tenshu.sync.getPendingPairingRequests
import org.tenshu.sync.initiatePairing
import org.tenshu.sync.startPairing
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * **Imported mail on more than one of the user's devices, through real sync**
 * (`docs/proposals/mail-private-email-service.md` §3.9 *Importing mail*).
 *
 * Each device runs the real `ImportMailMessage`, `SaveMailDraft`, `SyncMail` and
 * `DeleteMailMessage` against its own store; rows travel through the in-process relay and every
 * peer applies them through ingest, and bytes reach another device only by the realm's content
 * plane. So it covers what the proxy's own tests run in one store: that an import's pieces,
 * source included, are published and pulled; that two devices importing one file make one
 * message; and that a Gmail draft imported on one device is edited, and deleted for good, on
 * another.
 */
class MailImportSyncSystemTest {

    /** A message imported on the phone reaches the tablet with its HTML body, its attachment and its source. */
    @Test
    fun anImportedMessage_reachesTheOtherDevice_withEveryPiece() = devices("phone", "tablet") { (phone, tablet) ->
        phone.import(RECEIVED_FILE)
        phone.mail.syncMail().orFail("syncMail")

        val id = importedMailMessageId(RECEIVED_FILE)
        val message = syncUntilFound(tablet) { rowOn(it, id) }
        assertEquals(MailFolder.ARCHIVE, message.folder, "an import is filed in Archive, never the Inbox")
        assertEquals(MailBodyFormat.HTML, message.bodyFormat)
        val pieces = syncUntilFound(tablet) { client -> piecesOn(client, id).takeIf { it.size == 3 } }

        assertEquals(HTML_BODY, pullOn(tablet, pieces.single { it.isBody }.attachmentId.get()).decodeToString())
        assertContentEquals(REPORT, pullOn(tablet, pieces.single { it.fileName.get() == "report.txt" }.attachmentId.get()))
        assertContentEquals(RECEIVED_FILE, pullOn(tablet, pieces.single { it.isSource }.attachmentId.get()))
    }

    /**
     * ⚠⚠ Both devices import one file before either syncs. Every row is derived from the file, so
     * the two writes are one message and one set of pieces, never two.
     */
    @Test
    fun aFileImportedOnBothDevicesBeforeEitherSyncs_isOneMessage() = devices("phone", "tablet") { (phone, tablet) ->
        phone.import(RECEIVED_FILE)
        tablet.import(RECEIVED_FILE)
        phone.mail.syncMail().orFail("syncMail")
        tablet.mail.syncMail().orFail("syncMail")
        system.syncUntilQuiet()

        val id = importedMailMessageId(RECEIVED_FILE)
        assertEquals(rowOn(phone, id), rowOn(tablet, id), "both devices hold the same row")
        for (device in listOf(phone, tablet)) {
            assertEquals(1, messagesOn(device).size, "[${device.deviceId}] one message, not two")
            assertEquals(3, piecesOn(device, id).size, "[${device.deviceId}] one set of pieces")
        }
        assertEquals(
            piecesOn(phone, id).map { it.attachmentId.get() }.toSet(),
            piecesOn(tablet, id).map { it.attachmentId.get() }.toSet(),
            "the same pieces on both",
        )
    }

    /**
     * ⚠⚠ A Gmail draft imported on the phone, edited on the tablet: the tablet did not write the
     * imported version, so it copies it before building on it (§3.8), and the edit reaches the phone.
     * The copy names the attachment's bytes, which only the phone holds: the phone declares the
     * copied row's edge, and the tablet pulls the bytes from the content plane. Deleted for good on
     * the tablet, it is gone from both, every piece row with it, and the phone's next `SyncMail`
     * deletes the files of the pieces the tablet's tombstones removed (§3.8 *Bytes of removed pieces*).
     */
    @Test
    fun anImportedDraft_editedOnTheOtherDevice_reachesBoth_andGoesForGoodFromBoth() = devices("phone", "tablet") { (phone, tablet) ->
        phone.import(DRAFT_FILE)
        phone.mail.syncMail().orFail("syncMail")
        val id = importedMailMessageId(DRAFT_FILE)
        val imported = syncUntilFound(tablet) { rowOn(it, id) }
        assertEquals(MailFolder.DRAFTS, imported.folder)
        assertEquals(0L, imported.sentAtEpochMs, "an unsent draft")
        assertEquals(importedDraftContentId(id), imported.contentId)

        tablet.mail.saveMailDraft(id, recipients = imported.parties, subject = imported.subject, body = EDITED).orFail("saveMailDraft")
        tablet.mail.syncMail().orFail("syncMail")

        val edited = syncUntilFound(phone) { client -> rowOn(client, id)?.takeIf { it.body == EDITED } }
        assertNotEquals(importedDraftContentId(id), edited.contentId, "the tablet built on a copy of the imported version")
        assertEquals(rowOn(tablet, id), edited, "both devices hold the edit")
        val agenda = assertNotNull(
            piecesOn(tablet, id).singleOrNull { it.contentId.get() == edited.contentId && it.fileName.get() == "agenda.txt" },
            "the edit carries the attachment",
        )
        assertNull(tablet.fileDatabase.readBytes(MailAttachment.localPathOf(agenda.blobId.get())), "sanity: the tablet never held the bytes")
        phone.mail.syncMail().orFail("syncMail")
        assertContentEquals(AGENDA, pullOn(tablet, agenda.attachmentId.get()))
        val phonesBlobs = piecesOn(phone, id).mapTo(mutableSetOf()) { it.blobId.get() }
        assertTrue(phonesBlobs.any { phone.fileDatabase.readBytes(MailAttachment.localPathOf(it)) != null }, "sanity: the phone holds the draft's bytes")

        tablet.mail.deleteMailMessage(id).orFail("deleteMailMessage")
        system.syncUntil("the draft is gone from the phone") { rowOn(phone, id) == null }
        system.syncUntilQuiet()
        for (device in listOf(phone, tablet)) {
            assertNull(rowOn(device, id), "[${device.deviceId}] the draft is gone")
            assertEquals(emptyList(), piecesOn(device, id).map { it.attachmentId.get() }, "[${device.deviceId}] every piece row is gone")
        }
        phone.mail.syncMail().orFail("syncMail")
        for (blob in phonesBlobs) {
            assertNull(phone.fileDatabase.readBytes(MailAttachment.localPathOf(blob)), "the phone still holds $blob")
        }
    }

    // ── harness ─────────────────────────────────────────────────────────────

    private lateinit var system: TestSystem

    private fun devices(vararg names: String, block: suspend (List<TestClient>) -> Unit) = runBlocking {
        val system = TestSystem.builder().stepped().build()
        try {
            this@MailImportSyncSystemTest.system = system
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

    private suspend fun TestClient.import(file: ByteArray) {
        mail.importMailMessage(file.toTByteArray(sessionContext.context)).orFail("importMailMessage")
    }

    private fun rowOn(client: TestClient, messageId: String): MailMessageValues? =
        (
            client.sessionContext.database.getData(
                DataId.StringDataId.create(context = client.sessionContext.context, type = MailMessage.ID, keyValue = messageId)
            ) as? MailMessage
            )?.values()

    private fun messagesOn(client: TestClient): List<MailMessage> =
        client.sessionContext.database.getArrayData(
            client.sessionContext.relationReference(org.tenshu.mail.MailService.Relations.MESSAGES)
        )?.toList().orEmpty().filterIsInstance<MailMessage>()

    private fun piecesOn(client: TestClient, messageId: String): List<MailAttachment> =
        client.sessionContext.database.getArrayData(
            client.sessionContext.relationReference(org.tenshu.mail.MailService.Relations.ATTACHMENTS)
        )?.toList().orEmpty().filterIsInstance<MailAttachment>().filter { it.messageId.get() == messageId }

    private suspend fun <T : Any> syncUntilFound(client: TestClient, find: (TestClient) -> T?): T {
        var found: T? = null
        system.syncUntil("[${client.deviceId}] holds what it looks for") { find(client).also { found = it } != null }
        return found!!
    }

    /** The bytes through `GetMailAttachmentData`, asked again each round until they arrive. */
    private suspend fun pullOn(client: TestClient, attachmentId: String): ByteArray {
        var bytes: ByteArray? = null
        system.syncUntil("[${client.deviceId}] pulled $attachmentId") {
            val result = client.mail.getMailAttachmentData(attachmentId)
            bytes = ((result as? TResult.Success<*>)?.value as? TByteArray)?.get()
            bytes != null
        }
        return bytes!!
    }

    private fun TResult<*>.orFail(what: String) {
        assertTrue(this is TResult.Success<*>, "$what failed: $this")
    }

    private companion object {
        const val HTML_BODY = "<p>Hi Alice, the <b>report</b> is attached.</p>"
        const val EDITED = "Edited on the tablet."
        val REPORT = "hello attachment\n".repeat(50).encodeToByteArray()
        val AGENDA = "1. lunch\n2. walk\n".encodeToByteArray()

        @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
        private fun base64(bytes: ByteArray) = kotlin.io.encoding.Base64.encode(bytes)

        private fun lines(vararg lines: String) = lines.joinToString("\r\n", postfix = "\r\n").encodeToByteArray()

        val RECEIVED_FILE = lines(
            "X-GM-THRID: 1790000000000000001",
            "X-Gmail-Labels: Inbox,Opened",
            "From: Carol Example <carol@example.org>",
            "To: alice@example.org",
            "Subject: Quarterly report",
            "Date: Thu, 10 Dec 2026 17:53:58 +0000",
            "Message-ID: <q1@example.org>",
            "MIME-Version: 1.0",
            "Content-Type: multipart/mixed; boundary=\"b1\"",
            "",
            "--b1",
            "Content-Type: text/html; charset=\"utf-8\"",
            "",
            HTML_BODY,
            "--b1",
            "Content-Type: text/plain; name=\"report.txt\"",
            "Content-Disposition: attachment; filename=\"report.txt\"",
            "Content-Transfer-Encoding: base64",
            "",
            base64(REPORT),
            "--b1--",
        )

        val DRAFT_FILE = lines(
            "X-GM-THRID: 1790000000000000002",
            "X-Gmail-Labels: Drafts,Opened",
            "From: alice@example.org",
            "To: dave@example.org",
            "Subject: Plans for Friday",
            "Date: Fri, 11 Dec 2026 08:00:00 +0000",
            "Message-ID: <d1@example.org>",
            "MIME-Version: 1.0",
            "Content-Type: multipart/mixed; boundary=\"b2\"",
            "",
            "--b2",
            "Content-Type: text/plain; charset=utf-8",
            "",
            "Draft text for Friday.",
            "--b2",
            "Content-Type: text/plain; name=\"agenda.txt\"",
            "Content-Disposition: attachment; filename=\"agenda.txt\"",
            "Content-Transfer-Encoding: base64",
            "",
            base64(AGENDA),
            "--b2--",
        )
    }
}
