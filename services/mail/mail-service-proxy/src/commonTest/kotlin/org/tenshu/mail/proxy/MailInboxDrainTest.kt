package org.tenshu.mail.proxy

import org.tenshu.mail.test.RecordingContentEmitter
import org.tenshu.mail.contentId
import org.tenshu.mail.common.importedMailContentId
import kotlinx.coroutines.test.TestScope
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import org.tenshu.core.TResult
import org.tenshu.core.toTByteArray
import org.tenshu.core.toTString
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailInboxKey
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailMessageValues
import org.tenshu.mail.MailOrigin
import org.tenshu.mail.MailParty
import org.tenshu.mail.MailSecurity
import org.tenshu.mail.MailService
import org.tenshu.mail.MailSyncResult
import org.tenshu.mail.common.InboxEnvelope
import org.tenshu.mail.common.MailRelayException
import org.tenshu.mail.common.append
import org.tenshu.mail.common.deliveredMailMessageId
import org.tenshu.mail.common.importedMailMessageId
import org.tenshu.mail.common.sealInboxDelivery
import org.tenshu.mail.deleteMailMessage
import org.tenshu.mail.importMailMessage
import org.tenshu.mail.moveMailMessage
import org.tenshu.mail.registerMailAddress
import org.tenshu.mail.syncMail
import org.tenshu.mail.proxy.impl.MOBILE_DATA_MAIL_BYTES
import org.tenshu.mail.proxy.impl.publishedMarker
import org.tenshu.mail.test.EDGE_NOW_MS
import org.tenshu.mail.test.MailTestUser
import org.tenshu.mail.test.MailTestWorld
import org.tenshu.mail.test.attachmentRows
import org.tenshu.mail.test.attachmentsOf
import org.tenshu.mail.test.bodyPieceOf
import org.tenshu.mail.test.environmentFor
import org.tenshu.mail.test.inboxKeys
import org.tenshu.mail.test.mailMessage
import org.tenshu.mail.test.mailMessages
import org.tenshu.mail.test.recordingEmitterHolder
import org.tenshu.mail.test.sourcePieceOf
import org.tenshu.mail.values
import org.tenshu.sync.common.SyncBlockEmitterHolder

/**
 * Draining the internet inbox (`mail-private-email-service.md` §3.10 *Draining*), with real
 * cryptography end to end: the test edge seals to the inbox key a device made, the device opens.
 * One test per row of §3.10's failure table, and the properties §3.10 names.
 */
class MailInboxDrainTest {

    private val address = "ana@tenshu.example"

    private val eml = mail(
        "From: Bob <bob@internet.example>",
        "To: Ana <ana@tenshu.example>",
        "Subject: Lunch on Thursday",
        "Date: Thu, 10 Dec 2026 12:00:00 +0000",
        "Message-ID: <lunch-1@internet.example>",
        "MIME-Version: 1.0",
        "Content-Type: multipart/mixed; boundary=\"b\"",
        "",
        "--b",
        "Content-Type: text/plain; charset=utf-8",
        "",
        "Shall we? ünïcödé",
        "--b",
        "Content-Type: application/octet-stream; name=\"menu.bin\"",
        "Content-Disposition: attachment; filename=\"menu.bin\"",
        "Content-Transfer-Encoding: base64",
        "",
        "AAECAwQFBgcICQ==",
        "--b--",
        "",
    )

    private fun mail(vararg lines: String): ByteArray = lines.joinToString("\r\n").encodeToByteArray()

    /** A message of exactly [bytes], of which [attachmentBytes] are an attachment's, before its encoding. */
    private fun mailOf(bytes: Int, attachmentBytes: Int = 0): ByteArray {
        fun build(padding: Int) = mail(
            "From: Bob <bob@internet.example>",
            "To: Ana <ana@tenshu.example>",
            "Subject: The photos",
            "Date: Thu, 10 Dec 2026 12:00:00 +0000",
            "Message-ID: <photos-$bytes-$attachmentBytes@internet.example>",
            "MIME-Version: 1.0",
            "Content-Type: multipart/mixed; boundary=\"b\"",
            "",
            "--b",
            "Content-Type: text/plain; charset=utf-8",
            "",
            *Array(padding / 72) { "x".repeat(70) },
            "x".repeat(padding % 72),
            "--b",
            "Content-Type: application/octet-stream; name=\"photos.bin\"",
            "Content-Disposition: attachment; filename=\"photos.bin\"",
            "Content-Transfer-Encoding: base64",
            "",
            *Array(attachmentBytes / 57) { "A".repeat(76) },
            "--b--",
            "",
        )
        val built = build(bytes - build(0).size)
        check(built.size == bytes) { "a message of ${built.size} bytes, not $bytes" }
        return built
    }

    private suspend fun MailTestUser.service(): MailService = environmentFor(proxy).getService(MailService.ID)

    private suspend fun MailTestUser.sync(): MailSyncResult {
        val result = service().syncMail()
        assertTrue(result is TResult.Success<*>, "$name: syncMail failed: $result")
        return result.value as MailSyncResult
    }

    private suspend fun MailTestUser.registered(): MailTestUser {
        val result = service().registerMailAddress(address.toTString(proxy.tContext))
        assertTrue(result is TResult.Success<*>, "$name: registerMailAddress failed: $result")
        return this
    }

    /** A second device of [of]'s user: its own store, the same inbox key synced into it. */
    private fun MailTestWorld.secondDevice(of: MailTestUser, name: String, holder: SyncBlockEmitterHolder? = null, readerVersion: Int = 1, syncGate: MailSyncGate? = null): MailTestUser {
        val device = user(name, keyPair = of.keyPair, blockEmitterHolder = holder, readerVersion = readerVersion, syncGate = syncGate)
        for (key in of.proxy.inboxKeys()) {
            device.proxy.sessionContext.saveData(
                MailInboxKey.create(device.proxy.tContext, key.keyId.get(), key.inboxId.get(), key.publicKey.get(), key.privateKey.get(), key.createdAtEpochMs.get()),
            )
        }
        return device
    }

    private fun MailTestUser.inboxId(): String = proxy.inboxKeys().single().inboxId.get()

    // ---- the receive path ---------------------------------------------------------------------

    @Test
    fun aDeliveredMessageIsDrainedIntoTheInbox_unread_andAcked() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana").registered()
        val delivered = world.edge().deliver(eml, to = address, mailFrom = "bob@internet.example", dmarc = "pass")

        val result = ana.sync()
        assertEquals(1L, result.received.get())
        assertEquals(0L, result.held.get())
        assertEquals(MailSyncResult.Outcome.COMPLETE, result.collectOutcome.get())

        val messageId = deliveredMailMessageId(delivered.delivery.deliveryId)
        val row = assertNotNull(ana.proxy.mailMessage(messageId)).values()
        assertEquals(MailFolder.INBOX, row.folder)
        assertFalse(row.read)
        assertEquals(MailOrigin.RECEIVED, row.origin)
        assertEquals("Lunch on Thursday", row.subject)
        assertEquals(address, row.identity)
        assertEquals(EDGE_NOW_MS, row.receivedAtEpochMs)
        assertEquals(1_796_904_000_000L, row.sentAtEpochMs, "the message's own Date")
        // The sender is an internet address entry, never a contact.
        val from = row.parties.single { it.role == MailParty.Role.FROM }
        assertEquals("bob@internet.example", from.address)
        assertTrue(MailSecurity.isVerifiedSender(row.security), "an aligned DMARC pass: ${row.security}")
        assertEquals("pass", MailSecurity.edgeResultsOf(row.security)["spf"])
        // The raw bytes are kept as the source piece, as the import keeps them.
        val source = assertNotNull(ana.proxy.sourcePieceOf(messageId))
        assertContentEquals(eml, ana.files.readBytes(org.tenshu.mail.MailAttachment.localPathOf(source.blobId.get()))?.get())
        assertEquals(1, ana.proxy.attachmentsOf(messageId).size)

        assertEquals(emptyList(), world.inbox.queued(ana.inboxId()), "acked")
        assertEquals(listOf(delivered.seq), world.inbox.acked.single().second)
    }

    @Test
    fun drainedMailMatchesWhatTheImportWritesForTheSameEml() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana").registered()
        val delivered = world.edge().deliver(eml, to = address)
        ana.sync()
        val drained = ana.proxy.mailMessage(deliveredMailMessageId(delivered.delivery.deliveryId))!!.values()

        val ben = world.user("ben")
        // The import dates by the message's `Date` unless it is after the device's clock.
        ben.clock.nowEpochMs = EDGE_NOW_MS
        assertTrue(ben.service().importMailMessage(eml.toTByteArray(ben.proxy.tContext)) is TResult.Success<*>)
        val imported = ben.proxy.mailMessage(importedMailMessageId(eml))!!.values()

        // ⚠ The content is the import's; only the key, its derived ids, and what the edge says differ.
        fun MailMessageValues.content() = listOf(parties, subject, preview, body, bodyFormat, attachmentCount, sizeBytes, internetMessageId, inReplyTo, references, sentAtEpochMs)
        assertEquals(imported.content(), drained.content())
        assertEquals(
            ben.proxy.attachmentsOf(importedMailMessageId(eml)).map { it.fileName.get() to it.sizeBytes.get() },
            ana.proxy.attachmentsOf(deliveredMailMessageId(delivered.delivery.deliveryId)).map { it.fileName.get() to it.sizeBytes.get() },
        )
        assertEquals(MailSecurity.IMPORTED, imported.security)
        assertTrue(drained.security.startsWith(MailSecurity.INTERNET))
    }

    @Test
    fun suspectedSpamGoesToSpam_read() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana").registered()
        val delivered = world.edge().deliver(eml, to = address, dmarc = "fail", spamScore = 9.5, spam = true)
        ana.sync()
        val row = ana.proxy.mailMessage(deliveredMailMessageId(delivered.delivery.deliveryId))!!.values()
        assertEquals(MailFolder.SPAM, row.folder)
        assertTrue(row.read, "never unread in Spam (D14)")
        assertFalse(MailSecurity.isVerifiedSender(row.security))
        assertEquals("fail", MailSecurity.edgeResultsOf(row.security)["dmarc"])
        assertEquals(MailSecurity.spamReasonOf(9.5), row.spamReason)
    }

    @Test
    fun aMessageIsKeyedByItsDeliveryId_neverItsMessageId() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana").registered()
        // The same bytes delivered twice are two deliveries: two rows, neither overwriting the other.
        val first = world.edge().deliver(eml, to = address)
        val second = world.edge().deliver(eml, to = address)
        ana.sync()
        assertNotNull(ana.proxy.mailMessage(deliveredMailMessageId(first.delivery.deliveryId)))
        assertNotNull(ana.proxy.mailMessage(deliveredMailMessageId(second.delivery.deliveryId)))
        assertEquals(2, ana.proxy.mailMessages().size)
    }

    @Test
    fun aForgedGmailThreadIdIsIgnored() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana").registered()
        val forged = mail("X-GM-THRID: 1234", "X-Gmail-Labels: Sent,Starred", "From: eve@internet.example", "Message-ID: <e@x>", "Subject: hi", "", "hi")
        val plain = mail("From: eve@internet.example", "Message-ID: <e@x>", "Subject: hi", "", "hi")
        val a = world.edge().deliver(forged, to = address)
        val b = world.edge().deliver(plain, to = address)
        ana.sync()
        val rowA = ana.proxy.mailMessage(deliveredMailMessageId(a.delivery.deliveryId))!!.values()
        val rowB = ana.proxy.mailMessage(deliveredMailMessageId(b.delivery.deliveryId))!!.values()
        assertEquals(rowB.threadId, rowA.threadId, "threaded by its Message-ID, as without the header")
        assertEquals(MailOrigin.RECEIVED, rowA.origin, "a sender's export labels make nothing the user's")
        assertEquals(MailFolder.INBOX, rowA.folder)
    }

    // ---- §3.10's properties --------------------------------------------------------------------

    @Test
    fun twoDevicesDrainingAtOnceWriteOneMessage() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana").registered()
        val laptop = world.secondDevice(ana, "ana-laptop")
        val delivered = world.edge().deliver(eml, to = address)

        // Both read the header before either acks it.
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        world.inbox.ackGate = gate
        coroutineScope {
            val runs = listOf(async { ana.sync() }, async { laptop.sync() })
            val id = deliveredMailMessageId(delivered.delivery.deliveryId)
            // Until both have written the row and wait at the ack (the work may run off the test thread).
            var spins = 0
            while ((ana.proxy.mailMessage(id) == null || laptop.proxy.mailMessage(id) == null) && spins++ < 100_000) {
                kotlinx.coroutines.yield()
                testScheduler.runCurrent()
            }
            assertNotNull(ana.proxy.mailMessage(deliveredMailMessageId(delivered.delivery.deliveryId)), "phone wrote it")
            assertNotNull(laptop.proxy.mailMessage(deliveredMailMessageId(delivered.delivery.deliveryId)), "laptop wrote it too")
            gate.complete(Unit)
            runs.awaitAll()
        }

        val id = deliveredMailMessageId(delivered.delivery.deliveryId)
        val onPhone = assertNotNull(ana.proxy.mailMessage(id)).values()
        val onLaptop = assertNotNull(laptop.proxy.mailMessage(id)).values()
        // The same key and the same values: when the two sync, they are one message.
        assertEquals(onPhone, onLaptop)
        assertEquals(ana.proxy.attachmentsOf(id).map { it.blobId.get() }, laptop.proxy.attachmentsOf(id).map { it.blobId.get() })
        assertEquals(1, ana.proxy.mailMessages().size)
        assertEquals(1, laptop.proxy.mailMessages().size)
        assertEquals(emptyList(), world.inbox.queued(ana.inboxId()))
    }

    @Test
    fun aReplayedHeaderChangesNothing() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana").registered()
        val delivered = world.edge().deliver(eml, to = address)
        val copy = world.inbox.queued(ana.inboxId()).single().let { org.tenshu.mail.test.FakeMailInbox.Message(it.seq, it.inboxId, it.header.copyOf(), it.chunks.toMutableList()) }
        ana.sync()
        val id = deliveredMailMessageId(delivered.delivery.deliveryId)
        // The user files it, then the server queues the old header again.
        assertTrue(ana.service().moveMailMessage(id, MailFolder.ARCHIVE) is TResult.Success<*>)
        val before = ana.proxy.mailMessage(id)!!.values()
        world.inbox.replay(copy)

        val result = ana.sync()
        assertEquals(0L, result.received.get())
        assertEquals(before, ana.proxy.mailMessage(id)!!.values(), "left exactly as the user filed it")
        assertEquals(emptyList(), world.inbox.queued(ana.inboxId()), "and acked")
    }

    @Test
    fun aCrashBetweenTheWriteAndTheAck_reReadsWithoutDuplicating() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana").registered()
        val delivered = world.edge().deliver(eml, to = address)
        world.inbox.failAcks = 1

        val first = ana.sync()
        assertEquals(MailSyncResult.Outcome.OFFLINE, first.collectOutcome.get())
        val id = deliveredMailMessageId(delivered.delivery.deliveryId)
        assertNotNull(ana.proxy.mailMessage(id), "the row is durable before the ack")
        assertEquals(1, world.inbox.queued(ana.inboxId()).size, "the ack was lost: still queued")

        val second = ana.sync()
        assertEquals(0L, second.received.get(), "already held: nothing new")
        assertEquals(1, ana.proxy.mailMessages().size)
        assertEquals(1, ana.proxy.attachmentsOf(id).size)
        assertEquals(emptyList(), world.inbox.queued(ana.inboxId()), "acked now")
    }

    @Test
    fun aMessageDeletedBeforeItsAck_isNotWrittenAgain() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana").registered()
        val delivered = world.edge().deliver(eml, to = address)
        world.inbox.failAcks = 1
        ana.sync()
        val id = deliveredMailMessageId(delivered.delivery.deliveryId)
        assertEquals(1, world.inbox.queued(ana.inboxId()).size, "the ack was lost")
        assertTrue(ana.service().deleteMailMessage(id) is TResult.Success<*>)

        val result = ana.sync()
        assertEquals(0L, result.received.get())
        assertNull(ana.proxy.mailMessage(id), "deleted for good stays deleted")
        assertEquals(emptyList(), world.inbox.queued(ana.inboxId()), "and acked")
    }

    @Test
    fun notAcked_untilItsPiecesAreOnTheContentPlane() = runTest {
        val world = MailTestWorld(backgroundScope)
        val (holder, emitter) = recordingEmitterHolder()
        val ana = world.user("ana", blockEmitterHolder = holder).registered()
        val delivered = world.edge().deliver(eml, to = address)
        emitter.failing = true

        assertEquals(1L, ana.sync().received.get())
        val id = deliveredMailMessageId(delivered.delivery.deliveryId)
        assertNotNull(ana.proxy.mailMessage(id))
        assertEquals(1, world.inbox.queued(ana.inboxId()).size, "the only other copy is kept while the bytes are on this device alone")
        assertTrue(world.inbox.acked.isEmpty())

        emitter.failing = false
        assertEquals(0L, ana.sync().received.get(), "already held: nothing new")
        assertEquals(emptyList(), world.inbox.queued(ana.inboxId()), "acked once published")
        assertTrue(emitter.published.isNotEmpty())
        assertEquals(1, ana.proxy.mailMessages().size)
    }

    /** ⚠⚠ A phone that never sees Wi-Fi would acknowledge nothing, and its inbox on the server would fill. */
    @Test
    fun anOrdinaryMessage_goesOnMobileDataToo_andIsAcked() = runTest {
        val world = MailTestWorld(backgroundScope)
        val (holder, emitter) = recordingEmitterHolder()
        val ana = world.user("ana", blockEmitterHolder = holder).registered()
        // As large as it may be, and its pieces together are more: the message as it came is what counts.
        world.edge().deliver(mailOf(bytes = MOBILE_DATA_MAIL_BYTES.toInt(), attachmentBytes = 570_000), to = address)
        emitter.waitsForWifi = true

        ana.sync()

        assertEquals(emptyList(), world.inbox.queued(ana.inboxId()))
        assertTrue(ana.proxy.attachmentRows().sumOf { it.sizeBytes.get() } > MOBILE_DATA_MAIL_BYTES, "sanity: more than one piece")
        assertEquals(ana.proxy.attachmentRows().map { it.blobId.get() }.toSet(), emitter.sentOnMobileData.toSet())
        assertEquals(emptySet(), emitter.queued)
    }

    /** A small piece that did not get through is not marked as handed over, and goes with the next run. */
    @Test
    fun anOrdinaryMessageWhoseUploadFailed_isSentAgainWithTheNextRun() = runTest {
        val world = MailTestWorld(backgroundScope)
        val (holder, emitter) = recordingEmitterHolder()
        val ana = world.user("ana", blockEmitterHolder = holder).registered()
        world.edge().deliver(eml, to = address)
        emitter.waitsForWifi = true
        emitter.losesSmall = true
        ana.sync()
        assertEquals(1, world.inbox.queued(ana.inboxId()).size)
        val files = ana.proxy.fileDatabase
        assertEquals(emptyList(), ana.proxy.attachmentRows().filter { files.fileSize(it.publishedMarker) != null })

        emitter.losesSmall = false
        ana.sync()

        assertEquals(emptyList(), world.inbox.queued(ana.inboxId()))
        assertTrue(emitter.sentOnMobileData.isNotEmpty())
    }

    /** ⚠⚠ An earlier version of this app handed every piece to the uploader, which kept it for Wi-Fi, and marked it. */
    @Test
    fun anOrdinaryMessageThatWasLeftWaitingForWifi_goesOnMobileDataWithTheNextRun() = runTest {
        val world = MailTestWorld(backgroundScope)
        val (holder, emitter) = recordingEmitterHolder()
        val ana = world.user("ana", blockEmitterHolder = holder).registered()
        world.edge().deliver(eml, to = address)
        emitter.sendsNothing = true
        ana.sync()
        val files = ana.proxy.fileDatabase
        ana.proxy.attachmentRows().forEach { files.writeRawByteArray(it.publishedMarker, byteArrayOf(1)) }
        assertTrue(emitter.queued.isNotEmpty(), "sanity")
        emitter.sendsNothing = false
        emitter.waitsForWifi = true

        ana.sync()

        assertEquals(emptyList(), world.inbox.queued(ana.inboxId()))
    }

    /** ⚠⚠ Nobody holds anything for an import, and an import is a whole mailbox. */
    @Test
    fun mailNobodyWaitsFor_waitsForWifi() = runTest {
        val world = MailTestWorld(backgroundScope)
        val (holder, emitter) = recordingEmitterHolder()
        val ana = world.user("ana", blockEmitterHolder = holder).registered()
        emitter.waitsForWifi = true
        ana.clock.nowEpochMs = EDGE_NOW_MS

        assertTrue(ana.service().importMailMessage(eml.toTByteArray(ana.proxy.tContext)) is TResult.Success<*>)
        ana.sync()

        assertTrue(emitter.published.isNotEmpty(), "sanity: handed to the uploader")
        assertEquals(emptyList(), emitter.sentOnMobileData)
    }

    /** ⚠⚠ Handed to the uploader is not uploaded: on mobile data it waits for Wi-Fi, and the phone can be lost before that. */
    @Test
    fun notAcked_whileItsPiecesWaitForWifi() = runTest {
        val world = MailTestWorld(backgroundScope)
        val (holder, emitter) = recordingEmitterHolder()
        val ana = world.user("ana", blockEmitterHolder = holder).registered()
        world.edge().deliver(mailOf(bytes = MOBILE_DATA_MAIL_BYTES.toInt() + 1), to = address)
        emitter.waitsForWifi = true

        repeat(2) { ana.sync() }
        assertEquals(1, world.inbox.queued(ana.inboxId()).size, "the server's copy is the only other one")
        val handedOver = emitter.published.size
        ana.sync()
        assertEquals(handedOver, emitter.published.size, "and is not handed over again with every run")
        assertEquals(0, emitter.questions, "what waits here is not there")

        emitter.relay += emitter.published.map { it.third }
        emitter.queued.clear()
        ana.sync()
        assertEquals(emptyList(), world.inbox.queued(ana.inboxId()))
    }

    /** What was handed over and is neither at the relay nor waiting to go is handed over again. */
    @Test
    fun aPieceThatGotLostOnItsWay_isPublishedAgain() = runTest {
        val world = MailTestWorld(backgroundScope)
        val (holder, emitter) = recordingEmitterHolder()
        val ana = world.user("ana", blockEmitterHolder = holder).registered()
        world.edge().deliver(eml, to = address)
        emitter.sendsNothing = true
        ana.sync()
        emitter.sendsNothing = false
        emitter.queued.clear()

        repeat(2) { ana.sync() }
        assertEquals(emptyList(), world.inbox.queued(ana.inboxId()))
        assertTrue(emitter.relay.isNotEmpty())
    }

    /** ⚠⚠ The phone wrote the rows and was lost before its upload. The server still has the message. */
    @Test
    fun aMessageWhoseWriterIsGone_isFilledInByAnotherDevice() = runTest {
        val world = MailTestWorld(backgroundScope)
        val relay = mutableSetOf<String>()
        val (phoneHolder, phoneEmitter) = recordingEmitterHolder(relay)
        val (laptopHolder, _) = recordingEmitterHolder(relay)
        val ana = world.user("ana", blockEmitterHolder = phoneHolder).registered()
        val laptop = world.secondDevice(ana, "ana-laptop", laptopHolder)
        val delivered = world.edge().deliver(eml, to = address)
        phoneEmitter.sendsNothing = true
        ana.sync()
        val id = deliveredMailMessageId(delivered.delivery.deliveryId)

        // The message's row reaches the laptop first, then those of its pieces.
        val context = laptop.proxy.sessionContext
        context.saveData(MailMessage.create(laptop.proxy.tContext, ana.proxy.mailMessage(id)!!.values()))
        laptop.clock.nowEpochMs = EDGE_NOW_MS + 24 * 3_600_000L
        laptop.sync()
        assertEquals(1, world.inbox.queued(ana.inboxId()).size, "a row that names no pieces yet says nothing about them")

        ana.proxy.attachmentRows().forEach { context.saveData(MailAttachment.create(laptop.proxy.tContext, it.values())) }
        laptop.clock.nowEpochMs = EDGE_NOW_MS + 23 * 3_600_000L
        val reads = world.inbox.chunkReads
        laptop.sync()
        assertEquals(reads, world.inbox.chunkReads, "the phone is about to upload them")
        assertEquals(1, world.inbox.queued(ana.inboxId()).size)

        laptop.clock.nowEpochMs = EDGE_NOW_MS + 25 * 3_600_000L
        laptop.service().moveMailMessage(id, MailFolder.ARCHIVE)
        assertEquals(0L, laptop.sync().received.get())
        val source = assertNotNull(laptop.proxy.sourcePieceOf(id))
        assertContentEquals(eml, laptop.files.readBytes(MailAttachment.localPathOf(source.blobId.get()))?.get())
        assertEquals(laptop.proxy.attachmentRows().map { it.blobId.get() }.toSet(), relay)
        assertEquals(emptyList(), world.inbox.queued(ana.inboxId()), "and acked")
        assertEquals(MailFolder.ARCHIVE, laptop.proxy.mailMessage(id)!!.values().folder, "left where the user filed it")
    }

    /** ⚠ A newer reader's version names pieces that this one cannot make. */
    @Test
    fun aMessageThatANewerReaderWrote_isLeftToThatVersion_andNotFetched() = runTest {
        val lost = lostWriter(writtenBy = 2, filledInBy = 1)
        val reads = lost.world.inbox.chunkReads
        lost.laptop.sync()

        assertEquals(reads, lost.world.inbox.chunkReads)
        assertEquals(importedMailContentId(lost.messageId, 2), lost.laptop.proxy.mailMessage(lost.messageId)!!.contentId.get())
        assertEquals(emptySet(), lost.relay)
        assertEquals(1, lost.world.inbox.queued(lost.phone.inboxId()).size, "kept for a device that can do it")
    }

    /** ⚠⚠ The phone is gone, and the user's other device was updated since. It is the only one that can still save the message. */
    @Test
    fun aMessageThatAnOlderReaderWrote_isReadAgainByThisOne() = runTest {
        val lost = lostWriter(writtenBy = 1, filledInBy = 2)
        lost.laptop.sync()

        val contentId = importedMailContentId(lost.messageId, 2)
        assertEquals(contentId, lost.laptop.proxy.mailMessage(lost.messageId)!!.contentId.get())
        val pieces = lost.laptop.proxy.attachmentRows().filter { it.contentId.get() == contentId }
        assertEquals(pieces.map { it.blobId.get() }.toSet(), lost.relay)
        assertEquals(emptyList(), lost.world.inbox.queued(lost.phone.inboxId()), "and acked")
    }

    /** ⚠⚠ Such a message has the edge's date, not its own. Left unread for that, it was fetched whole with every run and never acked. */
    @Test
    fun aMessageWithNoDateOfItsOwn_isReadAgainToo() = runTest {
        val undated = eml.decodeToString().split("\r\n").filterNot { it.startsWith("Date:") }.joinToString("\r\n")
        val lost = lostWriter(writtenBy = 1, filledInBy = 2, message = undated.encodeToByteArray())
        lost.laptop.sync()

        assertEquals(importedMailContentId(lost.messageId, 2), lost.laptop.proxy.mailMessage(lost.messageId)!!.contentId.get())
        assertEquals(emptyList(), lost.world.inbox.queued(lost.phone.inboxId()), "and acked")
    }

    /** For days a phone can have mail to upload. Its user's other devices must not ask the relay for it with every run. */
    @Test
    fun whatAnotherDeviceHasStillToUpload_isAskedForLessAndLessOften() = runTest {
        val lost = lostWriter(writtenBy = 1, filledInBy = 1, gate = MailSyncGate())
        lost.laptop.clock.nowEpochMs = EDGE_NOW_MS + 3_600_000L
        repeat(31) { lost.laptop.sync() }
        assertEquals(5 * lost.laptop.proxy.attachmentRows().size, lost.laptopEmitter.questions, "with the runs 1, 3, 6, 11 and 20")

        lost.relay += lost.phone.proxy.attachmentRows().map { it.blobId.get() }
        repeat(8) { lost.laptop.sync() }
        assertEquals(emptyList(), lost.world.inbox.queued(lost.phone.inboxId()), "and acked when it is there")
    }

    private class LostWriter(
        val world: MailTestWorld,
        val relay: MutableSet<String>,
        val phone: MailTestUser,
        val laptop: MailTestUser,
        val laptopEmitter: RecordingContentEmitter,
        val messageId: String,
    )

    /** A phone of reader version [writtenBy] took a message and is gone before its upload; its rows reached a laptop a day later. */
    private suspend fun TestScope.lostWriter(writtenBy: Int, filledInBy: Int, gate: MailSyncGate? = null, message: ByteArray = eml): LostWriter {
        val world = MailTestWorld(backgroundScope)
        val relay = mutableSetOf<String>()
        val (phoneHolder, phoneEmitter) = recordingEmitterHolder(relay)
        val (laptopHolder, laptopEmitter) = recordingEmitterHolder(relay)
        val phone = world.user("ana", blockEmitterHolder = phoneHolder, readerVersion = writtenBy).registered()
        val laptop = world.secondDevice(phone, "ana-laptop", laptopHolder, readerVersion = filledInBy, syncGate = gate)
        val delivered = world.edge().deliver(message, to = address)
        phoneEmitter.sendsNothing = true
        phone.sync()
        val id = deliveredMailMessageId(delivered.delivery.deliveryId)
        val context = laptop.proxy.sessionContext
        context.saveData(MailMessage.create(laptop.proxy.tContext, phone.proxy.mailMessage(id)!!.values()))
        phone.proxy.attachmentRows().forEach { context.saveData(MailAttachment.create(laptop.proxy.tContext, it.values())) }
        laptop.clock.nowEpochMs = EDGE_NOW_MS + 25 * 3_600_000L
        return LostWriter(world, relay, phone, laptop, laptopEmitter, id)
    }

    @Test
    fun aHeldMessage_isNotFetchedAgainOnEveryRun() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana", syncGate = MailSyncGate()).registered()
        world.edge().deliver(eml, to = address)
        val queued = world.inbox.queued(ana.inboxId()).single()
        queued.chunks[0] = queued.chunks[0]!!.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }

        assertEquals(1L, ana.sync().held.get())
        val afterFirst = world.inbox.chunkReads
        assertTrue(afterFirst > 0)
        // Held after a fetch: skipped for one run, then two, then four.
        assertEquals(1L, ana.sync().held.get(), "still counted held")
        assertEquals(afterFirst, world.inbox.chunkReads, "not fetched again at once")
        ana.sync()
        assertTrue(world.inbox.chunkReads > afterFirst, "fetched again after the skip")
        val afterSecond = world.inbox.chunkReads
        ana.sync()
        ana.sync()
        assertEquals(afterSecond, world.inbox.chunkReads, "skipped twice as long the second time")
        assertEquals(1, world.inbox.queued(ana.inboxId()).size, "kept on the server throughout")
    }

    @Test
    fun aHeaderThatOpensWithTheWrongKey_isKept() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana").registered()
        val key = ana.proxy.inboxKeys().single()
        // The key id this device holds, sealed to another key.
        val other = world.crypto.generateKeyPair()
        val sealed = sealInboxDelivery(world.crypto, eml, key.inboxId.get(), key.keyId.get(), other.publicKey, InboxEnvelope("bob@x", address), EDGE_NOW_MS)
        world.inbox.append(key.inboxId.get(), "0123456789abcdef0123456789abcdef", sealed)

        val result = ana.sync()
        assertEquals(1L, result.held.get())
        assertEquals(emptyList(), ana.proxy.mailMessages())
        assertEquals(1, world.inbox.queued(key.inboxId.get()).size)
    }

    /** The filter judged one `From`, this device reads another: whatever the sender wrote, the pass is not for it. */
    @Test
    fun aDmarcPassForAnotherDomain_showsNothingAsVerified() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana").registered()
        val forged = mapOf(
            "mallory@evil.example ceo@bank.example" to "evil.example",
            "<mallory@evil.example> (<ceo@bank.example>)" to "evil.example",
            // The row cannot hold the first address (a control character), so it shows the second.
            "mall\u0007ory@evil.example, ceo@bank.example" to "evil.example",
        )
        for ((from, judged) in forged) {
            world.edge().deliver("From: $from\r\nSubject: hi\r\n\r\nbody\r\n".encodeToByteArray(), to = address, dmarcDomain = judged)
        }
        world.edge().deliver("From: a@mail.bank.example\r\nSubject: real\r\n\r\nbody\r\n".encodeToByteArray(), to = address, dmarcDomain = "bank.example")
        ana.sync()
        val rows = ana.proxy.mailMessages().map { it.values() }
        assertEquals(forged.size + 1, rows.size)
        val shown = rows.associate { row -> row.parties.firstOrNull { it.role == MailParty.Role.FROM }?.address to MailSecurity.isVerifiedSender(row.security) }
        assertEquals(setOf("a@mail.bank.example"), shown.filterValues { it }.keys)
        assertEquals(false, shown["ceo@bank.example"], "the forgeries reach the row as the bank's: $shown")
    }

    @Test
    fun aServerChunkCountThatDisagreesWithTheHeader_isKept() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana").registered()
        world.edge().deliver(eml, to = address)
        world.inbox.queued(ana.inboxId()).single().chunks.add(ByteArray(16))

        val result = ana.sync()
        assertEquals(1L, result.held.get())
        assertEquals(0, world.inbox.chunkReads, "nothing fetched for a count the header does not name")
        assertEquals(emptyList(), ana.proxy.mailMessages())
        assertEquals(1, world.inbox.queued(ana.inboxId()).size)
    }

    // ---- §3.10's failure table, row by row -----------------------------------------------------

    @Test
    fun aHeaderNoKeyHereOpens_isKept_forADeviceThatHasTheKey() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana").registered()
        // A key made on another device, not yet synced here: same inbox, another key id.
        val other = world.crypto.generateKeyPair()
        val sealed = sealInboxDelivery(world.crypto, eml, ana.inboxId(), "ffeeddccbbaa9988", other.publicKey, InboxEnvelope("bob@x", address), EDGE_NOW_MS)
        world.inbox.append(ana.inboxId(), "0123456789abcdef0123456789abcdef", sealed)

        val result = ana.sync()
        assertEquals(1L, result.held.get())
        assertEquals(0L, result.received.get())
        assertEquals(emptyList(), ana.proxy.mailMessages())
        assertEquals(1, world.inbox.queued(ana.inboxId()).size, "kept")
        assertTrue(world.inbox.acked.isEmpty())
    }

    @Test
    fun aHeaderOfANewerFormat_isDeferred_andKept() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana").registered()
        val key = ana.proxy.inboxKeys().single()
        val sealed = sealInboxDelivery(world.crypto, eml, key.inboxId.get(), key.keyId.get(), key.publicKey.get(), InboxEnvelope("bob@x", address), EDGE_NOW_MS)
        val newer = sealed.header.copyOf().also { it[0] = 2 }
        world.inbox.append(key.inboxId.get(), "0123456789abcdef0123456789abcdef", org.tenshu.mail.common.SealedInboxDelivery(sealed.deliveryId, newer, sealed.chunks))

        val result = ana.sync()
        assertEquals(1L, result.deferred.get())
        assertEquals(emptyList(), ana.proxy.mailMessages())
        assertEquals(1, world.inbox.queued(key.inboxId.get()).size, "kept, for an app that reads it")
    }

    @Test
    fun aMissingChunk_isKept_andNothingIsWritten() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana").registered()
        world.edge().deliver(eml, to = address)
        world.inbox.queued(ana.inboxId()).single().chunks[0] = null

        val result = ana.sync()
        assertEquals(1L, result.held.get())
        assertEquals(emptyList(), ana.proxy.mailMessages())
        assertEquals(1, world.inbox.queued(ana.inboxId()).size)
    }

    @Test
    fun aWrongHashOrTamperedChunk_isKept_andNothingIsWritten() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana").registered()
        world.edge().deliver(eml, to = address)
        val queued = world.inbox.queued(ana.inboxId()).single()
        queued.chunks[0] = queued.chunks[0]!!.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }

        val result = ana.sync()
        assertEquals(1L, result.held.get())
        assertEquals(emptyList(), ana.proxy.mailMessages())
        assertEquals(1, world.inbox.queued(ana.inboxId()).size)
    }

    @Test
    fun aServerThatCannotBeReached_leavesEverythingQueued() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana").registered()
        world.edge().deliver(eml, to = address)
        world.inbox.failWith = MailRelayException.Kind.TRANSPORT
        assertEquals(MailSyncResult.Outcome.OFFLINE, ana.sync().collectOutcome.get())
        assertEquals(emptyList(), ana.proxy.mailMessages())
        world.inbox.failWith = null
        assertEquals(1L, ana.sync().received.get())
    }

    @Test
    fun aDeviceWithNoInboxKeyDrainsNothing() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana")
        val result = ana.sync()
        assertEquals(0L, result.received.get())
        assertEquals(MailSyncResult.Outcome.COMPLETE, result.collectOutcome.get())
        assertNull(world.inbox.acked.firstOrNull())
    }
}
