package org.tenshu.mail.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.InvalidParameter
import org.tenshu.core.TByteArray
import org.tenshu.core.TResult
import org.tenshu.core.entity.DataId
import org.tenshu.core.toTByteArray
import org.tenshu.mail.AddMailAttachment
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailOutboxEntry
import org.tenshu.mail.MailParty
import org.tenshu.mail.MailService
import org.tenshu.mail.MailSyncResult
import org.tenshu.mail.RemoveMailAttachment
import org.tenshu.mail.addMailAttachment
import org.tenshu.mail.common.receivedMailMessageId
import org.tenshu.mail.deleteMailMessage
import org.tenshu.mail.getMailAttachmentData
import org.tenshu.mail.hasAttachments
import org.tenshu.mail.moveMailMessage
import org.tenshu.mail.removeMailAttachment
import org.tenshu.mail.saveMailDraft
import org.tenshu.mail.sendMailMessage
import org.tenshu.mail.syncMail
import org.tenshu.mail.values
import org.tenshu.mail.test.FakeMailRelay
import org.tenshu.mail.test.MailTestUser
import org.tenshu.mail.test.MailTestWorld
import org.tenshu.mail.test.RecordingTombstoneEmitter
import org.tenshu.mail.test.SignedOutMailRelay
import org.tenshu.mail.test.addContact
import org.tenshu.mail.test.attachmentRows
import org.tenshu.mail.test.attachmentsOf
import org.tenshu.mail.test.environmentFor
import org.tenshu.mail.test.mailMessage
import org.tenshu.mail.test.mailMessages
import org.tenshu.mail.test.outbox
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Attachments, with real cryptography between two users over an in-memory mail server and share
 * plane (`mail-private-email-service.md` §3.8).
 */
class MailAttachmentTest {

    private suspend fun MailTestUser.service(): MailService = environmentFor(proxy).getService(MailService.ID)

    private fun content(size: Int, seed: Int = 1) = ByteArray(size) { (it * 31 + seed).toByte() }

    private fun ok(result: TResult<*>, what: String) = assertTrue(result is TResult.Success<*>, "$what failed: $result")

    private fun reason(result: TResult<*>): Pair<String, String> {
        assertTrue(result is TResult.Failure<*>, "expected a failure, got $result")
        val error = result.error
        assertTrue(error is InvalidParameter, "expected InvalidParameter, got $error")
        return error.name.get() to error.reason.get()
    }

    private suspend fun MailTestUser.draft(id: String, to: List<MailTestUser>, body: String = "Hi") =
        ok(service().saveMailDraft(id, to.map { MailParty.to(it.fingerprint) }, "Hello", body), "$name: saveMailDraft")

    private suspend fun MailTestUser.attach(id: String, fileName: String, bytes: ByteArray, mime: String = "application/pdf") =
        ok(service().addMailAttachment(id, fileName, mime, bytes.toTByteArray(proxy.tContext)), "$name: addMailAttachment")

    private suspend fun MailTestUser.send(id: String) = ok(service().sendMailMessage(id), "$name: sendMailMessage")

    private suspend fun MailTestUser.sync(): MailSyncResult {
        val result = service().syncMail()
        assertTrue(result is TResult.Success<*>, "$name: syncMail failed: $result")
        return assertNotNull(result.value as? MailSyncResult)
    }

    private suspend fun MailTestUser.bytesOf(attachment: MailAttachment): ByteArray? {
        val result = service().getMailAttachmentData(attachment.attachmentId.get())
        assertTrue(result is TResult.Success<*>, "$name: getMailAttachmentData failed: $result")
        return (result.value as? TByteArray)?.get()
    }

    private fun MailTestUser.received(from: MailTestUser, wireId: String): MailMessage? =
        proxy.mailMessage(receivedMailMessageId(from.fingerprint, wireId))

    private fun MailTestUser.receivedAttachments(from: MailTestUser, wireId: String): List<MailAttachment> =
        proxy.attachmentsOf(receivedMailMessageId(from.fingerprint, wireId))

    // ---- a draft's attachments ------------------------------------------------------------------

    @Test
    fun attachingAFileStoresItOnTheDevice_andPutsItOnTheDraft() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        alice.draft("m1", to = emptyList())
        val pdf = content(1_000)

        alice.attach("m1", "report.pdf", pdf)

        val row = alice.proxy.attachmentsOf("m1").single()
        assertEquals("report.pdf", row.fileName.get())
        assertEquals("application/pdf", row.mimeType.get())
        assertEquals(1_000L, row.sizeBytes.get())
        assertEquals("", row.shareId.get(), "a draft's attachment is not on the relay")
        assertContentEquals(pdf, alice.bytesOf(row))

        val message = alice.proxy.mailMessage("m1")!!
        assertEquals(true, message.hasAttachments)
        assertEquals(1L, message.attachmentCount.get())
        assertEquals(row.contentId.get(), message.contentId.get())
        assertEquals("Hello".length + "Hi".length + 1_000L, message.sizeBytes.get())
        assertEquals(emptyList(), world.shareRelay.shareIds(), "attaching uploaded something")
    }

    /**
     * ⚠⚠ Every change writes the whole set under a new content id, so the merger's whole-content
     * rule carries a complete set whichever device's edit wins.
     */
    @Test
    fun everyChangeToTheAttachmentsWritesTheWholeSetUnderANewContentId() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        alice.draft("m1", to = emptyList())
        alice.attach("m1", "a.txt", content(10, seed = 1))
        val first = alice.proxy.mailMessage("m1")!!.contentId.get()
        alice.attach("m1", "b.txt", content(20, seed = 2))
        val second = alice.proxy.mailMessage("m1")!!.contentId.get()

        assertNotEquals(first, second)
        val both = alice.proxy.attachmentsOf("m1")
        assertEquals(listOf("a.txt", "b.txt"), both.map { it.fileName.get() })
        assertEquals(listOf(0L, 1L), both.map { it.position.get() })
        assertTrue(both.all { it.contentId.get() == second })
        assertContentEquals(content(10, seed = 1), alice.bytesOf(both[0]), "the first file was lost when the second was attached")

        ok(alice.service().removeMailAttachment("m1", both[0].attachmentId.get()), "removeMailAttachment")
        val third = alice.proxy.mailMessage("m1")!!.contentId.get()
        assertNotEquals(second, third)
        val left = alice.proxy.attachmentsOf("m1").single()
        assertEquals("b.txt", left.fileName.get())
        assertEquals(0L, left.position.get(), "the gap in the positions was not closed")
        assertContentEquals(content(20, seed = 2), alice.bytesOf(left))

        ok(alice.service().removeMailAttachment("m1", left.attachmentId.get()), "remove the last one")
        val bare = alice.proxy.mailMessage("m1")!!
        assertEquals("", bare.contentId.get())
        assertEquals(0L, bare.attachmentCount.get())
        assertEquals("Hello".length + "Hi".length + 0L, bare.sizeBytes.get())
    }

    /** ⚠ A draft edit must carry the attachments across, like every other field. */
    @Test
    fun editingTheTextKeepsTheAttachments() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        alice.draft("m1", to = emptyList())
        alice.attach("m1", "a.txt", content(10))

        alice.draft("m1", to = emptyList(), body = "A longer body")

        assertEquals(listOf("a.txt"), alice.proxy.attachmentsOf("m1").map { it.fileName.get() })
        val message = alice.proxy.mailMessage("m1")!!
        assertEquals(true, message.hasAttachments)
        assertEquals("Hello".length + "A longer body".length + 10L, message.sizeBytes.get())
    }

    @Test
    fun attachingIsRefused_forABadName_tooMuch_orAMessageThatIsNotADraft() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        val service = alice.service()
        alice.draft("m1", to = listOf(bob))
        fun bytes(size: Int) = ByteArray(size).toTByteArray(alice.proxy.tContext)

        assertEquals(
            AddMailAttachment.Params.FILE_NAME to InvalidParameter.Reasons.BAD_FORMAT,
            reason(service.addMailAttachment("m1", "../secrets.txt", "", bytes(1))),
        )
        assertEquals(
            AddMailAttachment.Params.MIME_TYPE to InvalidParameter.Reasons.BAD_FORMAT,
            reason(service.addMailAttachment("m1", "a.txt", "text plain", bytes(1))),
        )
        assertEquals(
            AddMailAttachment.Params.MESSAGE_ID to InvalidParameter.Reasons.GONE,
            reason(service.addMailAttachment("nope", "a.txt", "", bytes(1))),
        )
        // The limit is on the message, not on one file.
        val half = (MailAttachment.MAX_BYTES_PER_MESSAGE / 2).toInt()
        ok(service.addMailAttachment("m1", "half.bin", "", bytes(half)), "half the limit")
        ok(service.addMailAttachment("m1", "other-half.bin", "", bytes(half)), "the other half")
        assertEquals(
            AddMailAttachment.Params.DATA to InvalidParameter.Reasons.OUT_OF_RANGE,
            reason(service.addMailAttachment("m1", "one-byte-more.bin", "", bytes(1))),
        )
        assertEquals(2, alice.proxy.attachmentsOf("m1").size, "a refused attachment was added anyway")

        // Sent mail is never rewritten.
        alice.send("m1")
        assertEquals(
            AddMailAttachment.Params.MESSAGE_ID to InvalidParameter.Reasons.OUT_OF_RANGE,
            reason(service.addMailAttachment("m1", "late.txt", "", bytes(1))),
        )
        assertEquals(
            RemoveMailAttachment.Params.MESSAGE_ID to InvalidParameter.Reasons.OUT_OF_RANGE,
            reason(service.removeMailAttachment("m1", alice.proxy.attachmentsOf("m1").first().attachmentId.get())),
        )
        assertEquals(2, alice.proxy.attachmentsOf("m1").size)
    }

    // ---- the round trip ---------------------------------------------------------------------------

    /** ⭐ M0's exit criterion: two paired users exchange mail with attachments. */
    @Test
    fun anAttachmentTravelsFromOneUserToAnother_andTheServersSeeNothingOfIt() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        val pdf = "a very recognisable sentence, twice over. ".repeat(40).encodeToByteArray()
        val photo = content(3_000, seed = 7)
        alice.draft("m1", to = listOf(bob))
        alice.attach("m1", "recognisable-name.pdf", pdf)
        alice.attach("m1", "photo.jpg", photo, mime = "image/jpeg")
        alice.clock.nowEpochMs = 5_000L
        alice.send("m1")

        // Sending is a local write: nothing is on either server until the next sync.
        assertEquals(emptyList(), world.shareRelay.shareIds())
        assertEquals(1L, alice.sync().delivered.get())
        assertEquals(2, world.shareRelay.shareIds().size, "one share per attachment")

        val sync = bob.sync()
        assertEquals(1L, sync.received.get())
        assertEquals(2L, sync.attachmentsFetched.get(), "the attachments were not fetched in the run that collected the mail")

        val message = assertNotNull(bob.received(alice, "m1"))
        assertEquals(true, message.hasAttachments)
        assertEquals("Hello".length + "Hi".length + pdf.size + 3_000L, message.sizeBytes.get())
        val received = bob.receivedAttachments(alice, "m1")
        assertEquals(listOf("recognisable-name.pdf", "photo.jpg"), received.map { it.fileName.get() })
        assertEquals(listOf("application/pdf", "image/jpeg"), received.map { it.mimeType.get() })
        assertContentEquals(pdf, bob.bytesOf(received[0]))
        assertContentEquals(photo, bob.bytesOf(received[1]))
        assertFalse(received.any { it.unavailable.get() })
        assertEquals(5_000L + MailAttachment.TRANSIT_MS, received[0].shareExpiresAtEpochMs.get(), "the share does not expire 30 days after sending")

        // ⚠⚠ Neither server holds the name or a byte of the file in the clear.
        for (shareId in world.shareRelay.shareIds()) {
            val stored = world.shareRelay.storedBytes(shareId).decodeToString()
            assertFalse(stored.contains("recognisable"), "the share plane holds plaintext")
        }
        // ⚠⚠ Bob's copy is his own: it outlives the share.
        world.shareRelay.shareIds().forEach { world.shareRelay.remove(it) }
        assertEquals(0L, bob.sync().attachmentsFetched.get())
        assertContentEquals(pdf, bob.bytesOf(received[0]), "Bob's copy went with the share")
        assertFalse(bob.receivedAttachments(alice, "m1").any { it.unavailable.get() }, "a local copy was marked unavailable")
    }

    @Test
    fun oneShareServesEveryRecipient_andEachKeepsTheirOwnCopy() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        val carol = world.user("carol")
        world.introduce(alice, bob)
        world.introduce(alice, carol)
        val file = content(500)
        alice.draft("m1", to = listOf(bob, carol))
        alice.attach("m1", "a.bin", file)
        alice.send("m1")

        assertEquals(2L, alice.sync().delivered.get())
        assertEquals(1, world.shareRelay.shareIds().size, "the file was uploaded once per recipient")
        bob.sync()
        carol.sync()

        assertContentEquals(file, bob.bytesOf(bob.receivedAttachments(alice, "m1").single()))
        assertContentEquals(file, carol.bytesOf(carol.receivedAttachments(alice, "m1").single()))
    }

    /** Two of one person's devices each collect the message: the same rows, and each its own bytes. */
    @Test
    fun twoDevicesOfTheRecipientWriteTheSameRows_andEachFetchesItsOwnCopy() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val phone = world.user("bob-phone")
        val laptop = world.user("bob-laptop", keyPair = phone.keyPair)
        val secret = world.introduce(alice, phone)
        laptop.proxy.addContact(alice.keyPair.publicKey, secret)
        val file = content(500)
        alice.draft("m1", to = listOf(phone))
        alice.attach("m1", "a.bin", file)
        alice.send("m1")
        alice.sync()

        // Both devices can collect a message before either acks it (the server's read deletes
        // nothing): put the same sealed copy back for the second device.
        val address = world.relay.addresses().single()
        val sealed = world.relay.sealedAt(address).single()
        phone.sync()
        world.relay.inject(address, sealed)
        laptop.sync()

        val onPhone = phone.receivedAttachments(alice, "m1").single()
        val onLaptop = laptop.receivedAttachments(alice, "m1").single()
        assertEquals(onPhone.attachmentId.get(), onLaptop.attachmentId.get(), "two devices wrote two rows for one attachment")
        assertEquals(onPhone.blobId.get(), onLaptop.blobId.get())
        assertContentEquals(file, phone.bytesOf(onPhone))
        assertContentEquals(file, laptop.bytesOf(onLaptop))
    }

    // ---- a device with no account session ---------------------------------------------------------

    /** A world where the devices named in [signedOut] hold no sending credential. */
    private class Sessions(scope: kotlinx.coroutines.CoroutineScope, vararg signedOut: String) {
        val server = FakeMailRelay()
        val withoutSession = SignedOutMailRelay(server)
        val world = MailTestWorld(scope, relay = server, relayFor = { if (it in signedOut) withoutSession else server })
    }

    /**
     * Writes this device's mail rows on [other], as realm sync carries them between two devices
     * of one person. ⚠ Rows only: attachment bytes do not sync (§3.8, *Owed*).
     */
    private fun MailTestUser.syncRowsTo(other: MailTestUser) {
        val ctx = other.proxy.executionContext
        proxy.attachmentRows().forEach { ctx.saveData(MailAttachment.create(ctx.context, it.values())) }
        proxy.mailMessages().forEach { ctx.saveData(MailMessage.create(ctx.context, it.values())) }
        proxy.outbox().forEach {
            ctx.saveData(
                MailOutboxEntry.create(
                    ctx.context, it.messageId.get(), it.recipientFingerprint.get(), it.queuedAtEpochMs.get(), it.state.get(), it.failure.get(),
                )
            )
        }
    }

    /**
     * ⚠⚠ A paired device has no account session, so the mail server would answer every post with
     * `401`. It must not ask, and it must still upload: it may be the only device with the bytes.
     */
    @Test
    fun aDeviceWithNoSessionPostsNothing_saysSo_andStillUploadsTheAttachmentsItHolds() = runTest {
        val sessions = Sessions(backgroundScope, "alice")
        val world = sessions.world
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        alice.draft("m1", to = listOf(bob))
        alice.attach("m1", "a.bin", content(500))
        alice.send("m1")

        val result = alice.sync()

        assertEquals(MailSyncResult.Outcome.NOT_SIGNED_IN, result.sendOutcome.get())
        assertEquals(MailSyncResult.Outcome.COMPLETE, result.collectOutcome.get())
        assertEquals(0L, result.delivered.get())
        assertEquals(1L, result.pending.get(), "the copy is still owed")
        assertEquals(emptyList(), sessions.withoutSession.postAttempts, "a device with no credential asked the server anyway")
        assertEquals(0, sessions.server.postAttempts.size)
        val row = alice.proxy.attachmentsOf("m1").single()
        assertNotEquals("", row.shareId.get(), "the attachment was not uploaded, so no other device can deliver the message")
        assertEquals(listOf(row.shareId.get()), world.shareRelay.shareIds())

        // The next run finds the share and uploads nothing more.
        assertEquals(MailSyncResult.Outcome.NOT_SIGNED_IN, alice.sync().sendOutcome.get())
        assertEquals(1, world.shareRelay.shareIds().size, "the same attachment was uploaded twice")
    }

    /**
     * The case a live run showed: a draft's attachment is on the paired device only, and the
     * message is sent from the device that has the session. Neither can deliver alone.
     */
    @Test
    fun theDeviceWithTheBytesUploads_andTheDeviceWithTheSessionDelivers() = runTest {
        val sessions = Sessions(backgroundScope, "alice-paired")
        val world = sessions.world
        val signedIn = world.user("alice")
        val paired = world.user("alice-paired", keyPair = signedIn.keyPair)
        val bob = world.user("bob")
        val secret = world.introduce(signedIn, bob)
        paired.proxy.addContact(bob.keyPair.publicKey, secret)
        val file = content(700)

        paired.draft("m1", to = listOf(bob))
        paired.attach("m1", "a.bin", file)
        paired.syncRowsTo(signedIn)
        signedIn.send("m1")

        // The session, not the bytes: nothing can go out yet.
        val first = signedIn.sync()
        assertEquals(0L, first.delivered.get())
        assertEquals(1L, first.pending.get())
        assertEquals(0, sessions.server.queued(), "the message was posted without its attachment")

        signedIn.syncRowsTo(paired)
        val upload = paired.sync()
        assertEquals(MailSyncResult.Outcome.NOT_SIGNED_IN, upload.sendOutcome.get())
        assertEquals(1L, upload.pending.get())
        assertEquals(emptyList(), sessions.withoutSession.postAttempts)

        paired.syncRowsTo(signedIn)
        val delivery = signedIn.sync()
        assertEquals(MailSyncResult.Outcome.COMPLETE, delivery.sendOutcome.get())
        assertEquals(1L, delivery.delivered.get())
        assertEquals(0L, delivery.pending.get())

        assertEquals(1L, bob.sync().attachmentsFetched.get())
        assertContentEquals(file, bob.bytesOf(bob.receivedAttachments(signedIn, "m1").single()))
    }

    /**
     * ⚠⚠ An entry another device has already delivered can still be on this one (its removal has
     * not arrived). It must not hide the entries behind it: stopping there left a later message's
     * attachment on this device for good.
     */
    @Test
    fun anEntryThatCannotBePostedHereDoesNotStopALaterMessagesUpload() = runTest {
        val sessions = Sessions(backgroundScope, "alice")
        val world = sessions.world
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        alice.draft("m1", to = listOf(bob)); alice.attach("m1", "one.bin", content(300, seed = 1)); alice.send("m1")
        alice.sync()
        assertEquals(listOf("m1"), alice.proxy.outbox().map { it.messageId.get() }, "the first entry is still here")

        alice.draft("m2", to = listOf(bob)); alice.attach("m2", "two.bin", content(400, seed = 2)); alice.send("m2")
        val result = alice.sync()

        assertEquals(MailSyncResult.Outcome.NOT_SIGNED_IN, result.sendOutcome.get())
        assertEquals(2L, result.pending.get())
        assertNotEquals("", alice.proxy.attachmentsOf("m2").single().shareId.get(), "the run stopped at the first entry")
        assertEquals(2, world.shareRelay.shareIds().size)
        assertEquals(emptyList(), sessions.withoutSession.postAttempts)
    }

    // ---- what can go wrong in transit -------------------------------------------------------------

    @Test
    fun aMessageWhoseAttachmentsCannotBeUploadedStaysOwed_andGoesOutLater() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        alice.draft("m1", to = listOf(bob))
        alice.attach("m1", "a.bin", content(500))
        alice.send("m1")

        world.shareRelay.failUploads = true
        assertEquals(0L, alice.sync().delivered.get())
        assertEquals(1, alice.proxy.outbox().size, "the delivery was dropped")
        // ⚠⚠ The message must not go out pointing at a share that is not there.
        assertEquals(0, world.relay.queued(), "the message was posted without its attachment")
        assertEquals("", alice.proxy.attachmentsOf("m1").single().shareId.get())

        world.shareRelay.failUploads = false
        assertEquals(1L, alice.sync().delivered.get())
        assertEquals(1L, bob.sync().attachmentsFetched.get())
    }

    /** A device that holds the draft's rows but not its bytes cannot send it; the one with the bytes does. */
    @Test
    fun aDeviceWithoutTheBytesLeavesTheDeliveryToTheOneThatHasThem() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        alice.draft("m1", to = listOf(bob))
        alice.attach("m1", "a.bin", content(500))
        alice.send("m1")
        val blob = MailAttachment.localPathOf(alice.proxy.attachmentsOf("m1").single().blobId.get())
        val bytes = alice.files.readBytes(blob)!!

        alice.files.deleteFile(blob) // as on a second device, which has the rows and not the file
        assertEquals(0L, alice.sync().delivered.get())
        assertEquals(1, alice.proxy.outbox().size)
        assertEquals(0, world.relay.queued())

        alice.files.writeByteArray(blob, bytes)
        assertEquals(1L, alice.sync().delivered.get())
    }

    @Test
    fun anUnreachableShareIsRetried_andAShareThatIsGoneIsMarkedUnavailable() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        alice.draft("m1", to = listOf(bob))
        alice.attach("m1", "a.bin", content(500))
        alice.send("m1")
        alice.sync()

        world.shareRelay.unreachable = true
        val offline = bob.sync()
        assertEquals(1L, offline.received.get(), "the message itself must arrive without its attachment")
        assertEquals(0L, offline.attachmentsFetched.get())
        val pending = bob.receivedAttachments(alice, "m1").single()
        assertEquals(false, pending.unavailable.get(), "an unreachable relay was taken for a missing share")
        assertNull(bob.bytesOf(pending))

        world.shareRelay.unreachable = false
        world.shareRelay.remove(world.shareRelay.shareIds().single())
        assertEquals(0L, bob.sync().attachmentsFetched.get())
        assertEquals(true, bob.receivedAttachments(alice, "m1").single().unavailable.get())

        // And it is not asked for again.
        val reads = world.shareRelay.descriptorReads
        bob.sync()
        assertEquals(reads, world.shareRelay.descriptorReads, "an unavailable attachment was fetched again")
    }

    /**
     * ⚠⚠ The relay decides what is gone, never the device's clock: `unavailable` syncs to every
     * device, and a clock a month fast must not write off attachments that are still there.
     */
    @Test
    fun theRelayDecidesWhenAShareHasExpired_notTheDevicesClock() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        alice.draft("m1", to = listOf(bob))
        alice.attach("m1", "a.bin", content(500))
        alice.draft("m2", to = listOf(bob))
        alice.attach("m2", "b.bin", content(500, seed = 2))
        alice.clock.nowEpochMs = 1_000L
        alice.send("m1")
        alice.send("m2")
        alice.sync()

        // Bob's clock is far past the transit window; the relay's is not.
        bob.clock.nowEpochMs = 1_000L + 2 * MailAttachment.TRANSIT_MS
        assertEquals(2L, bob.sync().attachmentsFetched.get(), "a fast clock wrote off a share the relay still serves")
        assertFalse(bob.receivedAttachments(alice, "m1").single().unavailable.get())

        // And the other way round: the relay has expired a share Bob's clock thinks is live.
        val carol = world.user("carol")
        world.introduce(alice, carol)
        alice.draft("m3", to = listOf(carol))
        alice.attach("m3", "c.bin", content(500, seed = 3))
        alice.send("m3")
        alice.sync()
        world.shareRelayNowEpochMs = 1_000L + MailAttachment.TRANSIT_MS + 1
        carol.clock.nowEpochMs = 1_000L
        val late = carol.sync()
        assertEquals(1L, late.received.get(), "the message is still delivered")
        assertEquals(0L, late.attachmentsFetched.get())
        assertEquals(true, carol.receivedAttachments(alice, "m3").single().unavailable.get())
    }

    /** ⚠ One share the relay keeps erroring for must not starve every attachment after it. */
    @Test
    fun aShareTheRelayErrorsForIsSkipped_andTheRestAreFetched() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        for (id in listOf("m1", "m2")) {
            alice.draft(id, to = listOf(bob))
            alice.attach(id, "$id.bin", content(500))
            alice.send(id)
        }
        alice.sync()
        val failing = alice.proxy.attachmentsOf("m1").single().shareId.get()
        world.shareRelay.erroring += failing

        assertEquals(1L, bob.sync().attachmentsFetched.get(), "an erroring share stopped the run")
        assertNotNull(bob.bytesOf(bob.receivedAttachments(alice, "m2").single()))
        val waiting = bob.receivedAttachments(alice, "m1").single()
        assertEquals(false, waiting.unavailable.get(), "a server error was taken for a missing share")

        world.shareRelay.erroring.clear()
        assertEquals(1L, bob.sync().attachmentsFetched.get())
    }

    /**
     * ⚠⚠ "Here" means the whole file. A write cut short by a crash or a full disk must be fetched
     * again, never served, and never uploaded as if it were the attachment.
     */
    @Test
    fun aFileCutShortIsNotTheAttachment() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        val file = content(500)
        alice.draft("m1", to = listOf(bob))
        alice.attach("m1", "a.bin", file)
        alice.send("m1")
        val senderPath = MailAttachment.localPathOf(alice.proxy.attachmentsOf("m1").single().blobId.get())

        // On the sender: a short file is not uploaded, and the message does not go out.
        alice.files.writeRawByteArray(senderPath, file.copyOf(100))
        assertEquals(0L, alice.sync().delivered.get())
        assertEquals(emptyList(), world.shareRelay.shareIds(), "a truncated file was uploaded")
        assertNull(alice.bytesOf(alice.proxy.attachmentsOf("m1").single()), "a truncated file was served")
        alice.files.writeRawByteArray(senderPath, file)
        assertEquals(1L, alice.sync().delivered.get())

        // On the recipient: a short file is fetched again over.
        world.shareRelay.unreachable = true
        bob.sync()
        val row = bob.receivedAttachments(alice, "m1").single()
        bob.files.writeRawByteArray(MailAttachment.localPathOf(row.blobId.get()), file.copyOf(100))
        assertNull(bob.bytesOf(row), "a truncated file was served")
        world.shareRelay.unreachable = false
        assertEquals(1L, bob.sync().attachmentsFetched.get(), "a truncated file was taken for the attachment")
        assertContentEquals(file, bob.bytesOf(row))
    }

    /** An upload that fails part-way takes its share back rather than leave it for 30 days. */
    @Test
    fun aFailedUploadRevokesWhatItStarted() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        alice.draft("m1", to = listOf(bob))
        alice.attach("m1", "a.bin", content(500))
        alice.send("m1")

        world.shareRelay.failChunkUploads = true
        assertEquals(0L, alice.sync().delivered.get())

        assertEquals(1, world.shareRelay.revoked.size)
        assertEquals(emptyList(), world.shareRelay.shareIds(), "a share nothing points at was left on the relay")
        assertEquals("", alice.proxy.attachmentsOf("m1").single().shareId.get())
    }

    // ---- a set that is not all here ---------------------------------------------------------------

    private fun MailTestUser.dropRow(row: MailAttachment) {
        proxy.executionContext.deleteData(
            DataId.StringDataId.create(context = proxy.tContext, type = MailAttachment.ID, keyValue = row.attachmentId.get())
        )
    }

    /**
     * ⚠⚠ The attachment rows reach a device by sync on their own. A message that names three and
     * has two here must never be sent, posted or rewritten as if it had two.
     */
    @Test
    fun aSetThatHasNotAllArrivedIsNeverSentShort() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        alice.draft("m1", to = listOf(bob))
        alice.attach("m1", "a.bin", content(100, seed = 1))
        alice.attach("m1", "empty.bin", ByteArray(0)) // invisible to any check that sums bytes
        val rows = alice.proxy.attachmentsOf("m1")
        val service = alice.service()

        // As on a device the second row has not reached yet.
        alice.dropRow(rows[1])
        assertEquals(InvalidParameter.Reasons.NOT_READY, reason(service.sendMailMessage("m1")).second)
        assertEquals(
            AddMailAttachment.Params.MESSAGE_ID to InvalidParameter.Reasons.NOT_READY,
            reason(service.addMailAttachment("m1", "c.bin", "", ByteArray(1).toTByteArray(alice.proxy.tContext))),
        )
        assertEquals(
            RemoveMailAttachment.Params.MESSAGE_ID to InvalidParameter.Reasons.NOT_READY,
            reason(service.removeMailAttachment("m1", rows[0].attachmentId.get())),
        )
        // ⚠ A text edit must not "repair" the count from the rows that happen to be here.
        alice.draft("m1", to = listOf(bob), body = "edited")
        assertEquals(2L, alice.proxy.mailMessage("m1")!!.attachmentCount.get())
        assertEquals(InvalidParameter.Reasons.NOT_READY, reason(service.sendMailMessage("m1")).second)
        assertEquals(0L, alice.proxy.mailMessage("m1")!!.sentAtEpochMs.get())
        assertEquals(emptyList(), alice.proxy.outbox())
    }

    /** The same rule in the outbox flush, which runs on every device that holds the delivery. */
    @Test
    fun theOutboxNeverPostsAMessageWithAShortSet() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        alice.draft("m1", to = listOf(bob))
        alice.attach("m1", "a.bin", content(100, seed = 1))
        alice.attach("m1", "b.bin", content(100, seed = 2))
        alice.send("m1")
        val second = alice.proxy.attachmentsOf("m1")[1]
        val values = second.values()

        alice.dropRow(second)
        assertEquals(0L, alice.sync().delivered.get())
        assertEquals(0, world.relay.queued(), "a message was posted with one of its two attachments")
        assertEquals(1, alice.proxy.outbox().size)

        alice.proxy.executionContext.saveData(MailAttachment.create(alice.proxy.tContext, values))
        assertEquals(1L, alice.sync().delivered.get())
        bob.sync()
        assertEquals(listOf("a.bin", "b.bin"), bob.receivedAttachments(alice, "m1").map { it.fileName.get() })
    }

    /** Rows of a draft edit that lost reach this device after the message was sent: they go. */
    @Test
    fun rowsOfAContentVersionThatLostAreRemovedOnceTheMessageIsFixed() = runTest {
        val world = MailTestWorld(backgroundScope)
        val tombstones = RecordingTombstoneEmitter()
        val alice = world.user("alice", tombstoneEmitter = tombstones)
        val bob = world.user("bob")
        world.introduce(alice, bob)
        alice.draft("m1", to = listOf(bob))
        alice.attach("m1", "kept.bin", content(100))
        alice.draft("d1", to = listOf(bob))
        alice.attach("d1", "draft.bin", content(100))
        alice.send("m1")
        val kept = alice.proxy.attachmentsOf("m1").single()
        fun late(messageId: String) = MailAttachment.create(
            alice.proxy.tContext,
            kept.values().copy(messageId = messageId, contentId = "other-device-edit", blobId = "other-blob", fileName = "late.bin"),
        )

        // As sync delivers them: one for the sent message, one for a draft still being edited.
        alice.proxy.executionContext.saveData(late("m1"))
        alice.proxy.executionContext.saveData(late("d1").let { MailAttachment.create(alice.proxy.tContext, it.values().copy(contentId = "other-draft-edit")) })
        alice.sync()

        assertEquals(listOf(kept.attachmentId.get()), alice.proxy.attachmentRows().filter { it.messageId.get() == "m1" }.map { it.attachmentId.get() })
        assertEquals(1, tombstones.emitted.count { it.first == "other-device-edit|0" })
        // ⚠ A draft's other sets stay: that edit may still win the merge.
        assertEquals(2, alice.proxy.attachmentRows().count { it.messageId.get() == "d1" })
        assertNotNull(alice.bytesOf(alice.proxy.attachmentsOf("m1").single()), "the kept attachment's bytes went with the stale row")
    }

    /** ⚠⚠ Bytes that do not open under the key in the message are never stored. */
    @Test
    fun aTamperedShareIsNeverStored() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        alice.draft("m1", to = listOf(bob))
        alice.attach("m1", "a.bin", content(500))
        alice.send("m1")
        alice.sync()
        world.shareRelay.tamper(world.shareRelay.shareIds().single())

        assertEquals(0L, bob.sync().attachmentsFetched.get())

        val row = bob.receivedAttachments(alice, "m1").single()
        assertEquals(true, row.unavailable.get())
        assertNull(bob.bytesOf(row), "tampered bytes were stored")
        assertNull(bob.files.readBytes(MailAttachment.localPathOf(row.blobId.get())))
    }

    // ---- clean-up -----------------------------------------------------------------------------------

    @Test
    fun sendingClearsTheSetsEarlierEditsLeftBehind_andDeletingTakesEverything() = runTest {
        val world = MailTestWorld(backgroundScope)
        val tombstones = RecordingTombstoneEmitter()
        val alice = world.user("alice", tombstoneEmitter = tombstones)
        val bob = world.user("bob")
        world.introduce(alice, bob)
        alice.draft("m1", to = listOf(bob))
        alice.attach("m1", "kept.bin", content(100, seed = 1))
        alice.attach("m1", "dropped.bin", content(200, seed = 2))
        val dropped = alice.proxy.attachmentsOf("m1")[1]
        ok(alice.service().removeMailAttachment("m1", dropped.attachmentId.get()), "removeMailAttachment")
        // Until the draft is sent, the superseded sets stay: another device's edit could still win.
        assertEquals(4, alice.proxy.attachmentRows().size)
        assertNotNull(alice.files.readBytes(MailAttachment.localPathOf(dropped.blobId.get())))

        alice.send("m1")

        val kept = alice.proxy.attachmentsOf("m1").single()
        assertEquals(listOf(kept.attachmentId.get()), alice.proxy.attachmentRows().map { it.attachmentId.get() })
        assertEquals(3, tombstones.emitted.count { it.second == MailAttachment.ID }, "a superseded row was removed without a tombstone")
        assertNull(alice.files.readBytes(MailAttachment.localPathOf(dropped.blobId.get())), "the removed file's bytes were kept")
        assertContentEquals(content(100, seed = 1), alice.bytesOf(kept), "the kept file's bytes went with the old sets")

        ok(alice.service().deleteMailMessage("m1"), "deleteMailMessage")
        assertEquals(emptyList(), alice.proxy.attachmentRows())
        assertEquals(4, tombstones.emitted.count { it.second == MailAttachment.ID })
        assertNull(alice.files.readBytes(MailAttachment.localPathOf(kept.blobId.get())))
    }

    @Test
    fun aDraftInTrashStillCannotBeSent_andKeepsItsAttachments() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        alice.draft("m1", to = listOf(bob))
        alice.attach("m1", "a.bin", content(100))
        ok(alice.service().moveMailMessage("m1", MailFolder.TRASH), "move")

        assertTrue(alice.service().sendMailMessage("m1") is TResult.Failure<*>)
        assertEquals(1, alice.proxy.attachmentsOf("m1").size)
    }
}
