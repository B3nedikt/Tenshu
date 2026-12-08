package org.tenshu.mail.server

import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.tenshu.core.TResult
import org.tenshu.core.common.util.toHexLower
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailParty
import org.tenshu.mail.MailService
import org.tenshu.mail.MailSyncResult
import org.tenshu.mail.common.ATTACHMENTS_ENVELOPE_VERSION
import org.tenshu.mail.common.MAX_MAIL_ENVELOPE_BYTES
import org.tenshu.mail.common.MailEnvelope
import org.tenshu.mail.common.deriveMailAddress
import org.tenshu.mail.common.encode
import org.tenshu.mail.common.receivedMailMessageId
import org.tenshu.mail.parties
import org.tenshu.mail.proxy.RestMailRelayClient
import org.tenshu.mail.saveMailDraft
import org.tenshu.mail.sendMailMessage
import org.tenshu.mail.server.mailbox.MailStore
import org.tenshu.mail.syncMail
import org.tenshu.mail.test.MailTestUser
import org.tenshu.mail.test.MailTestWorld
import org.tenshu.mail.test.environmentFor
import org.tenshu.mail.test.mailMessage
import org.tenshu.mail.test.outbox
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * ⭐ The whole path, with nothing faked: the mail feature service of two users, its real HTTP
 * client ([RestMailRelayClient]), **this server's real routes**, real entitlement tokens and real
 * encryption (`mail-private-email-service.md` §3.5–§3.7).
 *
 * The feature service's own tests use an in-memory stand-in for this server. This is what proves
 * the two agree: the routes, the JSON bodies, the credential header and the status codes.
 */
class MailServerEndToEndTest {

    private val issuer = TestIssuer()

    private fun config(maxMailPerAddress: Int = MailServerConfig.DEFAULT_MAX_MAIL_PER_ADDRESS) = MailServerConfig(
        devMode = false,
        entitlementIssuerPublicKeyB64 = issuer.publicKeyB64,
        maxMailPerAddress = maxMailPerAddress,
    )

    /** Each user's current token; `null` models a device with no commerce session. */
    private val tokens = HashMap<String, String?>()

    private fun ApplicationTestBuilder.world(scope: CoroutineScope): MailTestWorld = MailTestWorld(
        coroutineScope = scope,
        relayFor = { name ->
            RestMailRelayClient(baseUrl = "", httpClient = client, entitlementTokenProvider = { tokens[name] })
        },
    )

    private fun run(
        config: MailServerConfig = config(),
        store: MailStore = MailStore(),
        block: suspend ApplicationTestBuilder.(world: MailTestWorld, store: MailStore) -> Unit,
    ) = testApplication {
        application { module(config, mailStore = store, nowEpochMillis = { TestIssuer.NOW_MS }) }
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            block(world(scope), store)
        } finally {
            scope.cancel()
        }
    }

    private fun MailTestWorld.account(name: String): MailTestUser {
        tokens[name] = issuer.token(ownerId = "owner-$name", accountWitness = "witness-$name")
        return user(name)
    }

    private suspend fun MailTestUser.service(): MailService = environmentFor(proxy).getService(MailService.ID)

    private suspend fun MailTestUser.sync(): MailSyncResult {
        val result = service().syncMail()
        assertTrue(result is TResult.Success<*>, "$name: syncMail failed: $result")
        return result.value as MailSyncResult
    }

    private suspend fun MailTestUser.send(id: String, to: MailTestUser, subject: String, body: String = "body") {
        assertTrue(service().saveMailDraft(id, listOf(MailParty.to(to.fingerprint)), subject, body) is TResult.Success<*>)
        assertTrue(service().sendMailMessage(id) is TResult.Success<*>)
    }

    @Test
    fun aMessageTravelsFromOneUserToAnotherThroughTheRealServer_andBack() = run { world, store ->
        val alice = world.account("alice")
        val bob = world.account("bob")
        val secret = world.introduce(alice, bob)

        alice.send("m1", to = bob, subject = "Lunch on Thursday?", body = "The usual place.")
        val delivery = alice.sync()
        assertEquals(1L, delivery.delivered.get())
        assertEquals(MailSyncResult.Outcome.COMPLETE, delivery.sendOutcome.get())
        assertEquals(1, store.recordCount(), "the server did not store the message")

        // What the server holds: one blob at the pair's address, and nothing readable in it.
        val address = deriveMailAddress(alice.keyPair.publicKey, bob.keyPair.publicKey, secret).toHexLower()
        val held = store.list(address, afterSeq = 0, limit = 10, nowMs = TestIssuer.NOW_MS).single()
        val visible = held.sealedMessage.decodeToString()
        // ⚠ Long needles only. The sealed bytes are random, so a two- or three-character string
        // turns up in them by chance often enough to fail this test now and then.
        for (plain in listOf("Lunch", "Thursday", "usual place", alice.fingerprint, bob.fingerprint)) {
            assertFalse(visible.contains(plain), "the server can read `$plain`")
        }

        val collection = bob.sync()
        assertEquals(1L, collection.received.get())
        assertEquals(MailSyncResult.Outcome.COMPLETE, collection.collectOutcome.get())
        val received = assertNotNull(bob.proxy.mailMessage(receivedMailMessageId(alice.fingerprint, "m1")))
        assertEquals("Lunch on Thursday?", received.subject.get())
        assertEquals("The usual place.", received.body.get())
        assertEquals(MailParty.from(alice.fingerprint), received.parties().first())
        assertEquals(MailFolder.INBOX, received.folder.get())
        assertEquals(0, store.recordCount(), "Bob stored the message but the server still holds it")

        // And the reply, in the same thread.
        val reply = bob.service().saveMailDraft("r1", listOf(MailParty.to(alice.fingerprint)), "Re: Lunch on Thursday?", "Yes.", threadId = received.threadId.get())
        assertTrue(reply is TResult.Success<*>)
        assertTrue(bob.service().sendMailMessage("r1") is TResult.Success<*>)
        assertEquals(1L, bob.sync().delivered.get())
        assertEquals(1L, alice.sync().received.get())
        val back = assertNotNull(alice.proxy.mailMessage(receivedMailMessageId(bob.fingerprint, "r1")))
        assertEquals("Yes.", back.body.get())
        assertEquals("m1", back.threadId.get())
        assertEquals(0, store.recordCount())
    }

    /** A paired device with no commerce session has no token: it cannot send, and must still receive. */
    @Test
    fun aDeviceWithNoToken_orAnExpiredOne_cannotSend_butStillReceives() = run { world, store ->
        val alice = world.account("alice")
        val bob = world.account("bob")
        world.introduce(alice, bob)
        bob.send("from-bob", to = alice, subject = "hello")
        bob.sync()

        tokens["alice"] = null
        alice.send("m1", to = bob, subject = "one")
        val noToken = alice.sync()
        // No token at all is this device's state, not the server's verdict: nothing is posted.
        assertEquals(MailSyncResult.Outcome.NOT_SIGNED_IN, noToken.sendOutcome.get())
        assertEquals(1L, noToken.pending.get())
        assertEquals(1L, noToken.received.get(), "a device that cannot send did not receive either")
        assertEquals(MailSyncResult.Outcome.COMPLETE, noToken.collectOutcome.get())

        tokens["alice"] = issuer.token(issuedAtSec = TestIssuer.NOW_SEC - 900, expiresAtSec = TestIssuer.NOW_SEC - 1)
        assertEquals(MailSyncResult.Outcome.NOT_ENTITLED, alice.sync().sendOutcome.get())
        tokens["alice"] = TestIssuer(seedText = "someone-else").token()
        assertEquals(MailSyncResult.Outcome.NOT_ENTITLED, alice.sync().sendOutcome.get())
        assertEquals(0, store.recordCount(), "the server stored mail sent without a valid token")

        // With a valid token the message that was owed all along goes out.
        tokens["alice"] = issuer.token(ownerId = "owner-alice", accountWitness = "witness-alice")
        assertEquals(1L, alice.sync().delivered.get())
        assertEquals(1L, bob.sync().received.get())
    }

    @Test
    fun aFullMailboxLeavesMailOwed_untilTheRecipientCollects() = run(config(maxMailPerAddress = 1)) { world, store ->
        val alice = world.account("alice")
        val bob = world.account("bob")
        world.introduce(alice, bob)
        alice.send("m1", to = bob, subject = "first")
        alice.send("m2", to = bob, subject = "second")

        val first = alice.sync()
        assertEquals(1L, first.delivered.get())
        assertEquals(1L, first.pending.get(), "the server's 429 was not treated as 'try again later'")
        assertEquals(MailSyncResult.Outcome.COMPLETE, first.sendOutcome.get())
        assertEquals(1, alice.proxy.outbox().size)

        assertEquals(1L, bob.sync().received.get()) // Bob empties the mailbox…
        assertEquals(1L, alice.sync().delivered.get()) // …and the second message fits.
        assertEquals(1L, bob.sync().received.get())
        assertEquals(
            setOf("first", "second"),
            listOf("m1", "m2").map { bob.proxy.mailMessage(receivedMailMessageId(alice.fingerprint, it))!!.subject.get() }.toSet(),
        )
        assertEquals(0, store.recordCount())
    }

    /**
     * The client's size limit and the server's are set in two modules. The largest message the
     * client will send must be one the server will take — or it would be queued and then refused.
     */
    @Test
    fun theLargestMessageTheClientAllowsFitsTheServersCap() = run { world, _ ->
        val alice = world.account("alice")
        val bob = world.account("bob")
        world.introduce(alice, bob)
        val service = alice.service()

        // The subject that makes the envelope exactly the client's limit. ⚠ The subject, not the
        // body: a body that long goes off the row and travels as a body part.
        fun envelope(subject: String) = MailEnvelope(
            v = ATTACHMENTS_ENVELOPE_VERSION,
            id = "big", thread = "big", to = listOf(bob.fingerprint), subject = subject, body = "big",
            sentAt = alice.clock.nowEpochMs,
        )
        val largest = "x".repeat(MAX_MAIL_ENVELOPE_BYTES - envelope("").encode().size)
        assertEquals(MAX_MAIL_ENVELOPE_BYTES, envelope(largest).encode().size)

        // One byte more is refused by the client, before anything is queued.
        assertTrue(service.saveMailDraft("too-big", listOf(MailParty.to(bob.fingerprint)), largest + "xxxx", "big") is TResult.Success<*>)
        assertTrue(service.sendMailMessage("too-big") is TResult.Failure<*>, "the client queued a message over its own limit")

        assertTrue(service.saveMailDraft("big", listOf(MailParty.to(bob.fingerprint)), largest, "big") is TResult.Success<*>)
        assertTrue(service.sendMailMessage("big") is TResult.Success<*>)

        val result = alice.sync()
        assertEquals(0L, result.failed.get(), "the server refused a message the client considered sendable")
        assertEquals(1L, result.delivered.get())
        assertEquals(1L, bob.sync().received.get())
        val received = assertNotNull(bob.proxy.mailMessage(receivedMailMessageId(alice.fingerprint, "big")))
        assertEquals(largest.length, received.subject.get().length)
    }

    @Test
    fun mailSurvivesAcrossManyMessages_inOrderOfSending() = run { world, _ ->
        val alice = world.account("alice")
        val bob = world.account("bob")
        world.introduce(alice, bob)
        // More than one server page (64).
        repeat(70) { alice.send("m$it", to = bob, subject = "No. $it") }
        assertEquals(70L, alice.sync().delivered.get())
        assertEquals(70L, bob.sync().received.get())
        val subjects = (0 until 70).map { bob.proxy.mailMessage(receivedMailMessageId(alice.fingerprint, "m$it"))?.subject?.get() }
        assertEquals((0 until 70).map { "No. $it" }, subjects)
        assertTrue(bob.proxy.mailMessage(receivedMailMessageId(alice.fingerprint, "m0")) is MailMessage)
    }
}
