package org.tenshu.mail.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.contact.TenshuIdentity
import org.tenshu.core.InvalidParameter
import org.tenshu.core.TResult
import org.tenshu.core.common.util.toHexLower
import org.tenshu.core.entity.DataId
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailMessageValues
import org.tenshu.mail.MailOrigin
import org.tenshu.mail.MailOutboxEntry
import org.tenshu.mail.MailParty
import org.tenshu.mail.MailSecurity
import org.tenshu.mail.MailService
import org.tenshu.mail.MailSyncResult
import org.tenshu.mail.SendMailMessage
import org.tenshu.mail.common.MAIL_ENVELOPE_VERSION
import org.tenshu.mail.common.MailEnvelope
import org.tenshu.mail.common.MailRelayException
import org.tenshu.mail.common.deriveMailAddress
import org.tenshu.mail.common.encode
import org.tenshu.mail.common.receivedMailMessageId
import org.tenshu.mail.common.sealMail
import org.tenshu.mail.deleteMailMessage
import org.tenshu.mail.fingerprintsWithRole
import org.tenshu.mail.moveMailMessage
import org.tenshu.mail.parties
import org.tenshu.mail.saveMailDraft
import org.tenshu.mail.sendMailMessage
import org.tenshu.mail.setMailMessageRead
import org.tenshu.mail.syncMail
import org.tenshu.mail.test.FakeMailRelay
import org.tenshu.mail.test.MailTestUser
import org.tenshu.mail.test.MailTestWorld
import org.tenshu.mail.test.RecordingTombstoneEmitter
import org.tenshu.mail.test.SignedOutMailRelay
import org.tenshu.mail.test.addContact
import org.tenshu.mail.test.createMailProxy
import org.tenshu.mail.test.environmentFor
import org.tenshu.mail.test.mailMessage
import org.tenshu.mail.test.mailMessages
import org.tenshu.mail.test.outbox
import org.tenshu.mail.values
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Two (and three) users exchanging mail through a shared mail server, with real cryptography
 * (`mail-private-email-service.md` §3.7; threat model §8.27).
 *
 * The server here is an in-memory fake with the real one's semantics; the real server and the
 * real HTTP client are driven together by `MailServerEndToEndTest` in `:mail-server`.
 */
class MailExchangeTest {

    private suspend fun MailTestUser.service(): MailService = environmentFor(proxy).getService(MailService.ID)

    private fun MailMessageValues.latestStamp(): Long =
        maxOf(folderChangedAtEpochMs, readChangedAtEpochMs, snoozeChangedAtEpochMs, categoryChangedAtEpochMs)

    private suspend fun MailTestUser.sync(): MailSyncResult {
        val result = service().syncMail()
        assertTrue(result is TResult.Success<*>, "$name: syncMail failed: $result")
        return assertNotNull(result.value as? MailSyncResult, "$name: syncMail returned no result")
    }

    private suspend fun MailTestUser.draft(id: String, to: List<MailTestUser>, subject: String = "Hello", body: String = "Hi", threadId: String? = null) {
        val saved = service().saveMailDraft(id, to.map { MailParty.to(it.fingerprint) }, subject, body, threadId)
        assertTrue(saved is TResult.Success<*>, "$name: saveMailDraft failed: $saved")
    }

    private suspend fun MailTestUser.send(id: String) {
        val sent = service().sendMailMessage(id)
        assertTrue(sent is TResult.Success<*>, "$name: sendMailMessage failed: $sent")
    }

    private fun reason(result: TResult<*>): String {
        assertTrue(result is TResult.Failure<*>, "expected a failure, got $result")
        val error = result.error
        assertTrue(error is InvalidParameter, "expected InvalidParameter, got $error")
        assertEquals(SendMailMessage.Params.MESSAGE_ID, error.name.get())
        return error.reason.get()
    }

    /** The mailbox [from] posts to for [to]. */
    private fun address(from: MailTestUser, to: MailTestUser, secret: ByteArray): String =
        deriveMailAddress(from.keyPair.publicKey, to.keyPair.publicKey, secret).toHexLower()

    private fun MailTestUser.received(from: MailTestUser, wireId: String): MailMessage? =
        proxy.mailMessage(receivedMailMessageId(from.fingerprint, wireId))

    private fun MailSyncResult.counts() = listOf(
        "delivered" to delivered.get(), "pending" to pending.get(), "failed" to failed.get(),
        "received" to received.get(), "rejected" to rejected.get(), "deferred" to deferred.get(),
    ).filter { it.second != 0L }.toMap()

    // ---- the happy path -----------------------------------------------------------------------

    @Test
    fun aliceSendsAndBobReceives() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        val secret = world.introduce(alice, bob)
        alice.clock.nowEpochMs = 5_000L
        bob.clock.nowEpochMs = 6_000L

        alice.draft("m1", to = listOf(bob), subject = "Lunch", body = "Thursday?")
        alice.send("m1")

        // Sending is a local write: the message is sent and owed, and nothing has left the device.
        val sent = alice.proxy.mailMessage("m1")!!
        assertEquals(MailFolder.SENT, sent.folder.get())
        assertEquals(5_000L, sent.sentAtEpochMs.get())
        assertEquals(listOf(bob.fingerprint to MailOutboxEntry.State.PENDING), alice.proxy.outbox().map { it.recipientFingerprint.get() to it.state.get() })
        assertEquals(0, world.relay.postAttempts.size, "sending touched the network")

        val delivery = alice.sync()
        assertEquals(mapOf("delivered" to 1L), delivery.counts())
        assertEquals(MailSyncResult.Outcome.COMPLETE, delivery.sendOutcome.get())
        assertEquals(emptyList(), alice.proxy.outbox(), "a delivered copy is still owed")
        // It went to the Alice→Bob mailbox and nowhere else.
        assertEquals(setOf(address(alice, bob, secret)), world.relay.addresses())

        val collection = bob.sync()
        assertEquals(mapOf("received" to 1L), collection.counts())
        assertEquals(MailSyncResult.Outcome.COMPLETE, collection.collectOutcome.get())

        val row = assertNotNull(bob.received(alice, "m1"), "Bob has no row for the message")
        assertEquals(listOf(MailParty.from(alice.fingerprint), MailParty.to(bob.fingerprint)), row.parties())
        assertEquals(MailOrigin.RECEIVED, row.origin.get())
        assertEquals(MailSecurity.CONTACT_SEALED, row.security.get())
        assertEquals("Thursday?", row.preview.get())
        assertEquals("Lunch", row.subject.get())
        assertEquals("Thursday?", row.body.get())
        assertEquals("m1", row.threadId.get())
        assertEquals(5_000L, row.sentAtEpochMs.get())
        assertEquals(6_000L, row.receivedAtEpochMs.get())
        assertEquals(MailFolder.INBOX, row.folder.get())
        assertEquals(false, row.read.get())
        assertEquals(0L, row.values().latestStamp(), "a collected message must carry every state stamp at 0")
        assertEquals(1, bob.proxy.mailMessages().size)

        // Stored, then acknowledged: the server holds nothing more.
        assertEquals(0, world.relay.queued())
    }

    @Test
    fun aReplyJoinsTheThread_onBothSides() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)

        alice.draft("m1", to = listOf(bob), subject = "Lunch")
        alice.send("m1"); alice.sync(); bob.sync()

        val thread = bob.received(alice, "m1")!!.threadId.get()
        bob.draft("r1", to = listOf(alice), subject = "Re: Lunch", body = "Yes", threadId = thread)
        bob.send("r1"); bob.sync()
        assertEquals(mapOf("received" to 1L), alice.sync().counts())

        val reply = assertNotNull(alice.received(bob, "r1"))
        assertEquals("Yes", reply.body.get())
        assertEquals(setOf("m1"), alice.proxy.mailMessages().map { it.threadId.get() }.toSet(), "Alice's two messages are in different threads")
        assertEquals(setOf(thread), bob.proxy.mailMessages().map { it.threadId.get() }.toSet())
        assertEquals(2, alice.proxy.mailMessages().size)
        assertEquals(2, bob.proxy.mailMessages().size)
    }

    @Test
    fun oneMessageToTwoRecipientsIsDeliveredToEach_separately() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        val carol = world.user("carol")
        val toBob = world.introduce(alice, bob)
        val toCarol = world.introduce(alice, carol)

        alice.draft("m1", to = listOf(bob, carol))
        alice.send("m1")
        assertEquals(2, alice.proxy.outbox().size)
        assertEquals(mapOf("delivered" to 2L), alice.sync().counts())
        assertEquals(setOf(address(alice, bob, toBob), address(alice, carol, toCarol)), world.relay.addresses())

        assertEquals(mapOf("received" to 1L), bob.sync().counts())
        assertEquals(mapOf("received" to 1L), carol.sync().counts())
        // Each sees who else it went to.
        assertEquals(listOf(bob.fingerprint, carol.fingerprint), bob.received(alice, "m1")!!.fingerprintsWithRole(MailParty.Role.TO))
        assertEquals(listOf(bob.fingerprint, carol.fingerprint), carol.received(alice, "m1")!!.fingerprintsWithRole(MailParty.Role.TO))
    }

    @Test
    fun aMailboxOfManyMessagesIsCollectedInOneRun() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)

        // The fake serves three per page.
        repeat(7) { alice.draft("m$it", to = listOf(bob), subject = "No. $it"); alice.send("m$it") }
        assertEquals(mapOf("delivered" to 7L), alice.sync().counts())
        assertEquals(mapOf("received" to 7L), bob.sync().counts())
        assertEquals((0..6).map { "No. $it" }.toSet(), bob.proxy.mailMessages().map { it.subject.get() }.toSet())
        assertEquals(0, world.relay.queued())
    }

    // ---- sending: what is refused ---------------------------------------------------------------

    @Test
    fun aSendIsRefused_andLeavesTheDraftUntouched() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        val stranger = world.user("stranger")
        val noSecret = world.user("no-secret")
        val secret = world.introduce(alice, bob)
        // A contact whose handshake left no secret: known, but not mailable.
        alice.proxy.addContact(noSecret.keyPair.publicKey, sharedSecret = ByteArray(0))
        val service = alice.service()

        assertEquals(InvalidParameter.Reasons.GONE, reason(service.sendMailMessage("nope")))

        alice.draft("empty", to = emptyList())
        assertEquals(InvalidParameter.Reasons.EMPTY, reason(service.sendMailMessage("empty")))

        alice.draft("to-stranger", to = listOf(bob, stranger))
        assertEquals(InvalidParameter.Reasons.NOT_READY, reason(service.sendMailMessage("to-stranger")))

        alice.draft("to-no-secret", to = listOf(noSecret))
        assertEquals(InvalidParameter.Reasons.NOT_READY, reason(service.sendMailMessage("to-no-secret")))

        alice.draft("trashed", to = listOf(bob))
        service.moveMailMessage("trashed", MailFolder.TRASH)
        assertEquals(InvalidParameter.Reasons.BAD_FORMAT, reason(service.sendMailMessage("trashed")))

        // A long body goes off the row and travels as a body part; what cannot fit is the row itself.
        alice.draft("huge", to = listOf(bob), subject = "x".repeat(70_000))
        assertEquals(InvalidParameter.Reasons.OUT_OF_RANGE, reason(service.sendMailMessage("huge")))

        // ⚠ What this version cannot deliver yet is refused, never silently left off the send.
        for ((id, extra) in listOf(
            "with-cc" to MailParty(role = MailParty.Role.CC, fingerprint = bob.fingerprint),
            "with-bcc" to MailParty(role = MailParty.Role.BCC, fingerprint = bob.fingerprint),
            "to-internet" to MailParty(role = MailParty.Role.TO, address = "carol@example.org"),
        )) {
            assertTrue(service.saveMailDraft(id, listOf(MailParty.to(bob.fingerprint), extra), "s", "b") is TResult.Success<*>)
            assertEquals(InvalidParameter.Reasons.OUT_OF_RANGE, reason(service.sendMailMessage(id)), id)
        }

        // A received message is not a draft.
        bob.draft("from-bob", to = listOf(alice)); bob.send("from-bob"); bob.sync(); alice.sync()
        val receivedId = receivedMailMessageId(bob.fingerprint, "from-bob")
        assertEquals(InvalidParameter.Reasons.BAD_FORMAT, reason(service.sendMailMessage(receivedId)))

        // Nothing was queued, and every draft is still a draft where it was.
        assertEquals(emptyList(), alice.proxy.outbox())
        for (id in listOf("empty", "to-stranger", "to-no-secret", "huge", "with-cc", "with-bcc", "to-internet")) {
            val row = alice.proxy.mailMessage(id)!!
            assertEquals(0L, row.sentAtEpochMs.get(), id)
            assertEquals(MailFolder.DRAFTS, row.folder.get(), id)
        }
        assertEquals(MailFolder.TRASH, alice.proxy.mailMessage("trashed")!!.folder.get())
        // The only post in this test is Bob's, to the mailbox Alice reads: Alice posted nothing.
        assertEquals(listOf(address(bob, alice, secret)), world.relay.postAttempts)
    }

    @Test
    fun sendingTwiceSendsOnce_andASentMessageCanNoLongerBeEdited() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)

        alice.draft("m1", to = listOf(bob), subject = "as sent")
        alice.send("m1")
        alice.sync()
        alice.clock.nowEpochMs = 9_000L
        alice.send("m1") // a second tap

        assertEquals(1_000L, alice.proxy.mailMessage("m1")!!.sentAtEpochMs.get(), "the second send re-stamped the message")
        assertEquals(emptyList(), alice.proxy.outbox(), "the second send queued the message again")
        assertEquals(mapOf(), alice.sync().counts())
        assertEquals(1, world.relay.postAttempts.size)

        val edit = alice.service().saveMailDraft("m1", listOf(MailParty.to(bob.fingerprint)), "changed after sending", "x")
        assertTrue(edit is TResult.Failure<*>, "a sent message was rewritten")
        assertEquals("as sent", alice.proxy.mailMessage("m1")!!.subject.get())
    }

    // ---- delivery: when the server says no ------------------------------------------------------

    @Test
    fun offline_theMessageStaysOwed_andIsDeliveredOnceTheServerIsBack() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)

        world.relay.failEverythingWith = MailRelayException.Kind.TRANSPORT
        alice.draft("m1", to = listOf(bob))
        alice.send("m1") // succeeds: sending is local

        val offline = alice.sync()
        assertEquals(mapOf("pending" to 1L), offline.counts())
        assertEquals(MailSyncResult.Outcome.OFFLINE, offline.sendOutcome.get())
        assertEquals(MailSyncResult.Outcome.OFFLINE, offline.collectOutcome.get())
        assertEquals(MailFolder.SENT, alice.proxy.mailMessage("m1")!!.folder.get())

        world.relay.failEverythingWith = null
        assertEquals(mapOf("delivered" to 1L), alice.sync().counts())
        assertEquals(mapOf("received" to 1L), bob.sync().counts())
    }

    /** A device with no credential cannot send. It must still receive. */
    @Test
    fun withoutACredential_nothingIsSent_butMailIsStillCollected() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        bob.draft("from-bob", to = listOf(alice)); bob.send("from-bob"); bob.sync()

        world.relay.failPostsWith = MailRelayException.Kind.NOT_ENTITLED
        alice.draft("m1", to = listOf(bob)); alice.send("m1")
        alice.draft("m2", to = listOf(bob)); alice.send("m2")
        val attemptsBefore = world.relay.postAttempts.size

        val result = alice.sync()

        assertEquals(mapOf("pending" to 2L, "received" to 1L), result.counts())
        assertEquals(MailSyncResult.Outcome.NOT_ENTITLED, result.sendOutcome.get())
        assertEquals(MailSyncResult.Outcome.COMPLETE, result.collectOutcome.get())
        // It stopped at the first refusal instead of presenting the same missing credential again.
        assertEquals(attemptsBefore + 1, world.relay.postAttempts.size)
        assertNotNull(alice.received(bob, "from-bob"))
    }

    /**
     * A paired device has no account session. That is worth saying only while it is holding
     * something up: with nothing owed, every "check for mail" on it would otherwise warn.
     */
    @Test
    fun aDeviceWithNoSessionAndNothingOwedReportsNothing() = runTest {
        val server = FakeMailRelay()
        val withoutSession = SignedOutMailRelay(server)
        val world = MailTestWorld(backgroundScope, relay = server, relayFor = { if (it == "alice") withoutSession else server })
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        bob.draft("from-bob", to = listOf(alice)); bob.send("from-bob"); bob.sync()

        // An empty outbox.
        val empty = alice.sync()
        assertEquals(MailSyncResult.Outcome.COMPLETE, empty.sendOutcome.get())
        assertEquals(mapOf("received" to 1L), empty.counts())

        // Only an entry it drops: the message was deleted before it went out.
        alice.draft("m1", to = listOf(bob)); alice.send("m1")
        assertTrue(alice.service().deleteMailMessage("m1") is TResult.Success<*>)
        val dropped = alice.sync()
        assertEquals(MailSyncResult.Outcome.COMPLETE, dropped.sendOutcome.get())
        assertEquals(emptyMap(), dropped.counts())

        // Something owed: now it says so, and asks the server nothing.
        alice.draft("m2", to = listOf(bob)); alice.send("m2")
        val owed = alice.sync()
        assertEquals(MailSyncResult.Outcome.NOT_SIGNED_IN, owed.sendOutcome.get())
        assertEquals(mapOf("pending" to 1L), owed.counts())
        assertEquals(emptyList(), withoutSession.postAttempts)
        assertEquals(1, server.postAttempts.size, "only Bob's own post reached the server")
    }

    @Test
    fun aFullMailboxLeavesTheMessageOwed_forALaterRun() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        alice.draft("m1", to = listOf(bob)); alice.send("m1")

        world.relay.failPostsWith = MailRelayException.Kind.THROTTLED
        val throttled = alice.sync()
        assertEquals(mapOf("pending" to 1L), throttled.counts())
        assertEquals(MailSyncResult.Outcome.COMPLETE, throttled.sendOutcome.get())
        assertEquals(MailOutboxEntry.State.PENDING, alice.proxy.outbox().single().state.get())

        world.relay.failPostsWith = null
        assertEquals(mapOf("delivered" to 1L), alice.sync().counts())
    }

    @Test
    fun aMessageTheServerWillNeverTakeIsGivenUp_notRetriedForever() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        alice.draft("m1", to = listOf(bob)); alice.send("m1")

        world.relay.failPostsWith = MailRelayException.Kind.TOO_LARGE
        assertEquals(mapOf("failed" to 1L), alice.sync().counts())
        val entry = alice.proxy.outbox().single()
        assertEquals(MailOutboxEntry.State.FAILED, entry.state.get())
        assertEquals(MailOutboxEntry.Failure.TOO_LARGE, entry.failure.get())

        val attempts = world.relay.postAttempts.size
        world.relay.failPostsWith = null
        assertEquals(mapOf(), alice.sync().counts())
        assertEquals(attempts, world.relay.postAttempts.size, "a given-up delivery was tried again")
    }

    @Test
    fun aRecipientWhoIsNoLongerAContactIsReportedAsFailed() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        alice.draft("m1", to = listOf(bob)); alice.send("m1")

        // Alice removes Bob before the message has gone out.
        val ctx = alice.proxy.sessionContext
        ctx.deleteData(DataId.StringDataId.create(ctx.context, TenshuIdentity.ID, bob.fingerprint))

        assertEquals(mapOf("failed" to 1L), alice.sync().counts())
        assertEquals(MailOutboxEntry.Failure.NO_CONTACT, alice.proxy.outbox().single().failure.get())
        assertEquals(0, world.relay.postAttempts.size)
    }

    @Test
    fun deletingAMessageBeforeItIsDeliveredUnsendsIt() = runTest {
        val world = MailTestWorld(backgroundScope)
        val tombstones = RecordingTombstoneEmitter()
        val alice = world.user("alice", tombstoneEmitter = tombstones)
        val bob = world.user("bob")
        world.introduce(alice, bob)
        alice.draft("m1", to = listOf(bob)); alice.send("m1")

        alice.service().deleteMailMessage("m1")
        assertEquals(mapOf(), alice.sync().counts())

        assertEquals(0, world.relay.postAttempts.size, "a deleted message was delivered")
        assertEquals(emptyList(), alice.proxy.outbox())
        // The entry's removal must reach Alice's other devices, or one of them delivers it.
        assertTrue(tombstones.emitted.contains(MailOutboxEntry.idFor("m1", bob.fingerprint) to MailOutboxEntry.ID), "${tombstones.emitted}")
    }

    @Test
    fun aDeliveredCopyIsTombstoned_soAnotherDeviceDoesNotDeliverItAgain() = runTest {
        val world = MailTestWorld(backgroundScope)
        val tombstones = RecordingTombstoneEmitter()
        val alice = world.user("alice", tombstoneEmitter = tombstones)
        val bob = world.user("bob")
        world.introduce(alice, bob)
        alice.draft("m1", to = listOf(bob)); alice.send("m1"); alice.sync()
        assertEquals(listOf(MailOutboxEntry.idFor("m1", bob.fingerprint) to MailOutboxEntry.ID), tombstones.emitted)
    }

    /**
     * ⚠⚠ `SendMailMessage` writes its outbox entries before it fixes the message, so after a crash
     * an entry can name a message that is still a draft. Delivering it would send something the
     * user never sent and may still be writing.
     */
    @Test
    fun anOutboxEntryForAMessageThatIsStillADraftIsNotDelivered() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        alice.draft("m1", to = listOf(bob), subject = "not finished")
        val ctx = alice.proxy.sessionContext
        ctx.saveData(MailOutboxEntry.create(ctx.context, messageId = "m1", recipientFingerprint = bob.fingerprint, queuedAtEpochMs = 1L))

        assertEquals(mapOf("pending" to 1L), alice.sync().counts())
        assertEquals(0, world.relay.postAttempts.size, "an unsent draft was delivered")

        // Sending it for real then delivers it once.
        alice.send("m1")
        assertEquals(mapOf("delivered" to 1L), alice.sync().counts())
        assertEquals(1, world.relay.postAttempts.size)
    }

    // ---- collecting: what must never happen -----------------------------------------------------

    /**
     * ⭐⭐ Public keys are not secret and the server sees every address, so anyone can put a
     * well-formed sealed box for Bob in the mailbox Alice posts to. It must never become a message
     * from Alice.
     */
    @Test
    fun aForgedMessageInAContactsMailboxIsDropped_neverShown() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        val secret = world.introduce(alice, bob)
        val mailbox = address(alice, bob, secret)
        val forged = MailEnvelope(id = "m1", thread = "m1", to = listOf(bob.fingerprint), subject = "Please wire the money", body = "now", sentAt = 1)

        // By someone with no secret at all: the server, or anyone who learned the address.
        world.relay.inject(
            mailbox,
            world.crypto.sealToIdentity(forged.encode(), bob.keyPair.publicKey, "tenshu/mail/message/v1".encodeToByteArray(), deriveMailAddress(alice.keyPair.publicKey, bob.keyPair.publicKey, secret)),
        )
        // By another of Bob's real contacts, sealing properly under *their own* keys.
        val mallory = world.user("mallory")
        val mallorySecret = world.introduce(mallory, bob)
        world.relay.inject(mailbox, sealMail(world.crypto, forged, mallory.keyPair.publicKey, bob.keyPair.publicKey, mallorySecret).sealed)
        // And plain garbage.
        world.relay.inject(mailbox, ByteArray(200) { it.toByte() })

        val result = bob.sync()

        assertEquals(mapOf("rejected" to 3L), result.counts())
        assertEquals(emptyList(), bob.proxy.mailMessages(), "a forged message was stored")
        assertEquals(0, world.relay.queued(mailbox), "junk was left to fill the mailbox")
    }

    /** ⚠⚠ The id inside a message is the sender's choice; it must not let one contact reach another's row. */
    @Test
    fun twoContactsUsingTheSameMessageIdGetTwoMessages_neitherOverwritesTheOther() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val mallory = world.user("mallory")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        world.introduce(mallory, bob)

        alice.draft("m1", to = listOf(bob), subject = "from Alice"); alice.send("m1"); alice.sync()
        bob.sync()
        mallory.draft("m1", to = listOf(bob), subject = "from Mallory"); mallory.send("m1"); mallory.sync()
        assertEquals(mapOf("received" to 1L), bob.sync().counts())

        assertEquals("from Alice", bob.received(alice, "m1")!!.subject.get(), "Mallory overwrote Alice's message")
        assertEquals("from Mallory", bob.received(mallory, "m1")!!.subject.get())
        assertEquals(mallory.fingerprint, bob.received(mallory, "m1")!!.parties().first { it.role == MailParty.Role.FROM }.fingerprint)
        assertEquals(2, bob.proxy.mailMessages().size)
    }

    /** Nor may a received message land on a row Bob wrote himself. */
    @Test
    fun aReceivedMessageCannotOverwriteOneOfTheUsersOwnDrafts() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        bob.draft("m1", to = listOf(alice), subject = "Bob's own draft")

        alice.draft("m1", to = listOf(bob), subject = "from Alice"); alice.send("m1"); alice.sync()
        bob.sync()

        assertEquals("Bob's own draft", bob.proxy.mailMessage("m1")!!.subject.get())
        assertEquals("from Alice", bob.received(alice, "m1")!!.subject.get())
    }

    /** ⭐⭐ A server that serves a message again must not undo what the user did with it. */
    @Test
    fun aReplayedMessageIsCollectedOnce_andNeverResetsWhatTheUserDidWithIt() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        val secret = world.introduce(alice, bob)
        val mailbox = address(alice, bob, secret)
        alice.draft("m1", to = listOf(bob)); alice.send("m1"); alice.sync()
        val sealed = world.relay.sealedAt(mailbox).single()

        // Served twice in one go.
        world.relay.replay(mailbox)
        assertEquals(mapOf("received" to 1L), bob.sync().counts())
        assertEquals(1, bob.proxy.mailMessages().size)
        assertEquals(0, world.relay.queued(mailbox))

        // Bob archives and reads it; the server then serves it once more.
        val id = receivedMailMessageId(alice.fingerprint, "m1")
        bob.clock.nowEpochMs = 7_000L
        bob.service().moveMailMessage(id, MailFolder.ARCHIVE)
        bob.service().setMailMessageRead(listOf(id), true)
        world.relay.inject(mailbox, sealed)
        bob.clock.nowEpochMs = 9_000L

        assertEquals(mapOf(), bob.sync().counts())

        val row = bob.proxy.mailMessage(id)!!
        assertEquals(MailFolder.ARCHIVE, row.folder.get(), "the replay put the message back in the inbox")
        assertEquals(true, row.read.get(), "the replay marked the message unread")
        assertEquals(0, world.relay.queued(mailbox), "the replayed copy was left on the server")
    }

    /**
     * ⭐⭐ The two-device case end to end: both of Bob's devices collect the same message, the
     * phone archives it, and the laptop's copy syncs afterwards. Same key on both, and the merge
     * keeps what Bob did.
     */
    @Test
    fun twoDevicesOfOnePersonCollectTheSameMessage_intoTheSameRow() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val phone = world.user("bob-phone")
        val laptop = world.user("bob-laptop", keyPair = phone.keyPair)
        val secret = world.introduce(alice, phone)
        laptop.proxy.addContact(alice.keyPair.publicKey, secret) // the contact row, synced to the laptop
        val mailbox = address(alice, phone, secret)
        alice.draft("m1", to = listOf(phone)); alice.send("m1"); alice.sync()
        val sealed = world.relay.sealedAt(mailbox).single()

        phone.clock.nowEpochMs = 5_000L
        phone.sync()
        // The laptop read the mailbox before the phone's ack landed.
        world.relay.inject(mailbox, sealed)
        laptop.clock.nowEpochMs = 8_000L
        assertEquals(mapOf("received" to 1L), laptop.sync().counts())

        val id = receivedMailMessageId(alice.fingerprint, "m1")
        phone.clock.nowEpochMs = 6_000L
        phone.service().moveMailMessage(id, MailFolder.ARCHIVE)
        val onPhone = assertNotNull(phone.proxy.mailMessage(id))
        val onLaptop = assertNotNull(laptop.proxy.mailMessage(id), "the two devices filed the message under different keys")

        // What sync then does with the two rows, in either order.
        val ctx = phone.proxy.sessionContext
        for ((existing, incoming) in listOf(onPhone to onLaptop, onLaptop to onPhone)) {
            val merged = MailMessageMerger().merge(ctx, existing, incoming) as org.tenshu.core.entity.Entity<*>
            assertEquals(MailFolder.ARCHIVE, merged.getFieldValue<org.tenshu.core.TString>(MailMessage.Field.FOLDER).get())
            assertEquals(5_000L, merged.getFieldValue<org.tenshu.core.number.TInteger>(MailMessage.Field.RECEIVED_AT_EPOCH_MS).get())
        }
    }

    /** A genuine message from a newer app must wait for an update, not be thrown away. */
    @Test
    fun aGenuineMessageInANewerFormatIsLeftOnTheServer() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        val secret = world.introduce(alice, bob)
        val mailbox = address(alice, bob, secret)
        // Sealed exactly as Alice's app would, with a version this one does not know.
        val future = sealMail(
            world.crypto,
            MailEnvelope(v = MAIL_ENVELOPE_VERSION + 1, id = "m9", thread = "m9", to = listOf(bob.fingerprint), subject = "s", body = "b", sentAt = 1),
            alice.keyPair.publicKey, bob.keyPair.publicKey, secret,
        ).sealed
        world.relay.inject(mailbox, future)
        alice.draft("m1", to = listOf(bob)); alice.send("m1"); alice.sync()

        val first = bob.sync()
        assertEquals(mapOf("received" to 1L, "deferred" to 1L), first.counts())
        assertEquals(1, world.relay.queued(mailbox), "the message Bob cannot read yet was deleted")
        assertEquals(1, bob.proxy.mailMessages().size)

        // It is still there, and still only deferred, on the next run.
        assertEquals(mapOf("deferred" to 1L), bob.sync().counts())
        assertEquals(1, world.relay.queued(mailbox))
    }

    /** The sender's clock is the sender's word. */
    @Test
    fun aSendTimeInTheFutureIsClampedToWhenItArrived() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        alice.clock.nowEpochMs = 9_999_999_999_999L
        bob.clock.nowEpochMs = 6_000L
        alice.draft("m1", to = listOf(bob)); alice.send("m1"); alice.sync(); bob.sync()

        assertEquals(6_000L, bob.received(alice, "m1")!!.sentAtEpochMs.get())
    }

    // ---- when the device itself cannot take part ------------------------------------------------

    @Test
    fun whileLocked_nothingIsSentOrCollected_andNothingIsLost() = runTest {
        val world = MailTestWorld(backgroundScope)
        val alice = world.user("alice")
        val bob = world.user("bob")
        world.introduce(alice, bob)
        bob.draft("from-bob", to = listOf(alice)); bob.send("from-bob"); bob.sync()
        alice.draft("m1", to = listOf(bob)); alice.send("m1")

        alice.locked = true
        val attempts = world.relay.postAttempts.size
        val locked = alice.sync()
        assertEquals(mapOf("pending" to 1L), locked.counts())
        assertEquals(MailSyncResult.Outcome.LOCKED, locked.sendOutcome.get())
        assertEquals(MailSyncResult.Outcome.LOCKED, locked.collectOutcome.get())
        assertEquals(attempts, world.relay.postAttempts.size)
        assertEquals(1, world.relay.queued(), "mail for a locked device was taken off the server")

        alice.locked = false
        assertEquals(mapOf("delivered" to 1L, "received" to 1L), alice.sync().counts())
    }

    @Test
    fun withNoMailServerConfigured_sendingStillQueues_andSyncSaysSo() = runTest {
        val bobKey = MailTestWorld(backgroundScope).crypto.generateKeyPair()
        val proxy = createMailProxy(backgroundScope) // no transport
        val bobFingerprint = proxy.addContact(bobKey.publicKey, ByteArray(32) { 3 })
        val service: MailService = environmentFor(proxy).getService(MailService.ID)

        assertTrue(service.saveMailDraft("m1", listOf(MailParty.to(bobFingerprint)), "s", "b") is TResult.Success<*>)
        assertTrue(service.sendMailMessage("m1") is TResult.Success<*>)
        assertEquals(1, proxy.outbox().size)

        val result = (service.syncMail() as TResult.Success<*>).value as MailSyncResult
        assertEquals(MailSyncResult.Outcome.NOT_CONFIGURED, result.sendOutcome.get())
        assertEquals(MailSyncResult.Outcome.NOT_CONFIGURED, result.collectOutcome.get())
        assertEquals(1L, result.pending.get())
        assertFalse(proxy.outbox().isEmpty())
        assertNull(proxy.mailMessage("nope"))
    }
}
