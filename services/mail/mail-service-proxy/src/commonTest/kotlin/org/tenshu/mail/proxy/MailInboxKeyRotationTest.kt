package org.tenshu.mail.proxy

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.tenshu.core.InvalidParameter
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.toTString
import org.tenshu.mail.MailInboxKey
import org.tenshu.mail.MailService
import org.tenshu.mail.MailSyncResult
import org.tenshu.mail.RotateMailInboxKey
import org.tenshu.mail.common.MailInboxRegistration
import org.tenshu.mail.common.MailRelayException
import org.tenshu.mail.common.deliveredMailMessageId
import org.tenshu.mail.registerMailAddress
import org.tenshu.mail.rotateMailInboxKey
import org.tenshu.mail.syncMail
import org.tenshu.mail.test.EDGE_NOW_MS
import org.tenshu.mail.test.FakeInboxRegistry
import org.tenshu.mail.test.MailTestUser
import org.tenshu.mail.test.MailTestWorld
import org.tenshu.mail.test.TestEdge
import org.tenshu.mail.test.createMailProxy
import org.tenshu.mail.test.environmentFor
import org.tenshu.mail.test.inboxKeys
import org.tenshu.mail.test.mailMessage

/**
 * Rotating the inbox key (`mail-private-email-service.md` §3.10 *Rotating the inbox key*), over the
 * real proxy, the fake registry and the test edge, with real cryptography.
 */
class MailInboxKeyRotationTest {

    private val ana1 = "ana@tenshu.example"
    private val ana2 = "ana.b@tenshu.example"

    /** A rotation moves every address the account holds; the registry allows one, aliases will allow more. */
    private fun severalAddressesWorld(scope: kotlinx.coroutines.CoroutineScope) =
        MailTestWorld(scope, registry = FakeInboxRegistry(addressesPerAccount = 2))

    private suspend fun MailTestUser.service(): MailService = environmentFor(proxy).getService(MailService.ID)

    private suspend fun MailTestUser.registerOk(address: String) {
        val result = service().registerMailAddress(address.toTString(proxy.tContext))
        assertTrue(result is TResult.Success<*>, "$name: registerMailAddress failed: $result")
    }

    private suspend fun MailTestUser.rotate(vararg addresses: String): TResult<*> = service().rotateMailInboxKey(addresses.toList())

    private suspend fun MailTestUser.rotateOk(vararg addresses: String): String {
        val result = rotate(*addresses)
        assertTrue(result is TResult.Success<*>, "$name: rotateMailInboxKey failed: $result")
        return (result.value as TString).get()
    }

    private suspend fun MailTestUser.sync(): MailSyncResult {
        val result = service().syncMail()
        assertTrue(result is TResult.Success<*>, "$name: syncMail failed: $result")
        return result.value as MailSyncResult
    }

    private fun MailTestUser.current(): MailInboxKey = assertNotNull(MailInboxKey.currentOf(proxy.inboxKeys()))

    private fun MailTestWorld.assertNames(address: String, key: MailInboxKey) {
        val registered = assertNotNull(registry.lookup(address), "$address is registered")
        assertEquals(key.keyId.get(), registered.keyId, "$address names the key")
        assertEquals(key.inboxId.get(), registered.inboxId, "$address names the key's inbox")
        assertContentEquals(key.publicKey.get(), registered.publicKey)
    }

    private fun mail(subject: String): ByteArray = listOf(
        "From: Bob <bob@internet.example>",
        "To: Ana <ana@tenshu.example>",
        "Subject: $subject",
        "Date: Thu, 10 Dec 2026 12:00:00 +0000",
        "Message-ID: <$subject@internet.example>",
        "Content-Type: text/plain; charset=utf-8",
        "",
        "Hello.",
        "",
    ).joinToString("\r\n").encodeToByteArray()

    @Test
    fun afterRotation_everyAddressNamesTheNewKey_andTheOldKeyStays() = runTest {
        val world = severalAddressesWorld(backgroundScope)
        val ana = world.user("ana")
        ana.registerOk(ana1)
        ana.registerOk(ana2)
        val old = ana.current()
        ana.clock.nowEpochMs += 1_000

        assertEquals(RotateMailInboxKey.Outcome.ROTATED, ana.rotateOk(ana1, " Ana.B@Tenshu.Example ", ana1))

        val new = ana.current()
        assertEquals(2, ana.proxy.inboxKeys().size, "the old key row stays")
        assertNotEquals(old.keyId.get(), new.keyId.get())
        assertNotEquals(old.inboxId.get(), new.inboxId.get(), "a new inbox, not the old one under a new key")
        assertTrue(MailInboxKey.isValidInboxId(new.inboxId.get()))
        world.assertNames(ana1, new)
        world.assertNames(ana2, new)
        // Each address once, normalised: duplicates are not registered twice.
        assertEquals(listOf(ana2, ana1), world.registry.registrationAttempts.drop(2))
    }

    /** ⚠⚠ The edge may have sealed to the old key before the registry named the new one. */
    @Test
    fun mailSealedToTheOldKeyBeforeRotation_isStillDrainedAndAcked() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana")
        ana.registerOk(ana1)
        val old = ana.current()
        val before = world.edge().deliver(mail("before"), to = ana1)
        assertEquals(old.inboxId.get(), before.inboxId)

        ana.clock.nowEpochMs += 1_000
        assertEquals(RotateMailInboxKey.Outcome.ROTATED, ana.rotateOk(ana1))
        val after = world.edge().deliver(mail("after"), to = ana1)
        assertEquals(ana.current().inboxId.get(), after.inboxId)
        assertNotEquals(before.inboxId, after.inboxId)

        val result = ana.sync()
        assertEquals(2L, result.received.get())
        assertEquals(0L, result.held.get())
        assertNotNull(ana.proxy.mailMessage(deliveredMailMessageId(before.delivery.deliveryId)), "sealed to the old key")
        assertNotNull(ana.proxy.mailMessage(deliveredMailMessageId(after.delivery.deliveryId)), "sealed to the new key")
        assertTrue(world.inbox.queued(before.inboxId).isEmpty(), "the old inbox is acked empty")
        assertTrue(world.inbox.queued(after.inboxId).isEmpty(), "the new inbox is acked empty")

        // And the old inbox is still read afterwards: a late append to it is not lost.
        // As an edge that looked the address up before the rotation and appended after it.
        val staleEdge = TestEdge(world.crypto, { MailInboxRegistration(old.inboxId.get(), old.keyId.get(), old.publicKey.get()) }, world.inbox, { EDGE_NOW_MS })
        val late = staleEdge.deliver(mail("late"), to = ana1)
        assertEquals(old.inboxId.get(), late.inboxId)
        assertEquals(1L, ana.sync().received.get())
        assertTrue(world.inbox.queued(old.inboxId.get()).isEmpty())
    }

    /** A registry that goes away part way leaves a state the next call with the same addresses completes. */
    @Test
    fun aRegistryFailureMidRotation_isCompletedByTheNextCall_underTheSameNewKey() = runTest {
        val world = severalAddressesWorld(backgroundScope)
        val ana = world.user("ana")
        ana.registerOk(ana1)
        ana.registerOk(ana2)
        val old = ana.current()
        ana.clock.nowEpochMs += 1_000

        // ana.b sorts first, so it is registered and ana is the one that fails.
        world.registry.failRegistrationOf = { if (it == ana1) MailRelayException.Kind.TRANSPORT else null }
        assertEquals(RotateMailInboxKey.Outcome.OFFLINE, ana.rotateOk(ana1, ana2))
        val new = ana.current()
        assertNotEquals(old.keyId.get(), new.keyId.get(), "the new key is current already")
        world.assertNames(ana2, new)
        world.assertNames(ana1, old)

        // Meanwhile mail to the address still on the old key arrives, and is drained.
        val meanwhile = world.edge().deliver(mail("meanwhile"), to = ana1)
        assertEquals(old.inboxId.get(), meanwhile.inboxId)
        assertEquals(1L, ana.sync().received.get())

        world.registry.failRegistrationOf = { MailRelayException.Kind.NOT_SIGNED_IN }
        assertEquals(RotateMailInboxKey.Outcome.NOT_SIGNED_IN, ana.rotateOk(ana1, ana2))

        world.registry.failRegistrationOf = null
        ana.clock.nowEpochMs += 1_000
        assertEquals(RotateMailInboxKey.Outcome.ROTATED, ana.rotateOk(ana1, ana2))
        assertEquals(2, ana.proxy.inboxKeys().size, "the retries made no further key")
        assertEquals(new.keyId.get(), ana.current().keyId.get())
        world.assertNames(ana1, new)
        world.assertNames(ana2, new)

        // Finished, the next rotation is a new one.
        ana.clock.nowEpochMs += 1_000
        assertEquals(RotateMailInboxKey.Outcome.ROTATED, ana.rotateOk(ana1, ana2))
        assertEquals(3, ana.proxy.inboxKeys().size)
        world.assertNames(ana1, ana.current())
        assertNotEquals(new.keyId.get(), ana.current().keyId.get())
    }

    /** ⚠⚠ A device whose clock is behind the one that made the current key still makes the newest. */
    @Test
    fun theNewKeyIsCurrent_evenWhenThisDevicesClockIsBehind() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana")
        ana.clock.nowEpochMs = 5_000_000L
        ana.registerOk(ana1)
        val old = ana.current()
        ana.clock.nowEpochMs = 1_000L

        assertEquals(RotateMailInboxKey.Outcome.ROTATED, ana.rotateOk(ana1))
        val new = ana.current()
        assertNotEquals(old.keyId.get(), new.keyId.get(), "the rotated key is current")
        assertTrue(new.createdAtEpochMs.get() > old.createdAtEpochMs.get())
        world.assertNames(ana1, new)
    }

    @Test
    fun anAddressAnotherAccountNowHolds_isLeft_andTheRestRotate() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana")
        ana.registerOk(ana1)
        world.user("eve").registerOk(ana2)
        val eves = assertNotNull(world.registry.lookup(ana2)).keyId
        ana.clock.nowEpochMs += 1_000

        assertEquals(RotateMailInboxKey.Outcome.SOME_TAKEN, ana.rotateOk(ana1, ana2))
        world.assertNames(ana1, ana.current())
        assertEquals(eves, world.registry.lookup(ana2)!!.keyId, "eve's stays eve's")

        // The rotation is complete: the next is a new one.
        ana.clock.nowEpochMs += 1_000
        ana.rotateOk(ana1)
        assertEquals(3, ana.proxy.inboxKeys().size)
    }

    /**
     * ⚠⚠ An address the account does not hold is left, whatever a claim on it would answer, never read
     * as offline, which would stall the rotation at it for good.
     */
    @Test
    fun anAddressTheAccountDoesNotHold_isLeft_andTheRestRotate() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana")
        ana.registerOk(ana1)
        ana.clock.nowEpochMs += 1_000

        assertEquals(RotateMailInboxKey.Outcome.SOME_TAKEN, ana.rotateOk(ana2, "postmaster@tenshu.example", ana1))
        world.assertNames(ana1, ana.current())
        assertEquals(null, world.registry.lookup(ana2))

        // The rotation is complete: the next is a new one.
        ana.clock.nowEpochMs += 1_000
        ana.rotateOk(ana1)
        assertEquals(3, ana.proxy.inboxKeys().size)
    }

    /** ⚠⚠ Another device removed ana2 and this one has not synced that: its rotation must not bring the address back. */
    @Test
    fun aRotationTakesNoRemovedAddressBack() = runTest {
        val world = severalAddressesWorld(backgroundScope)
        val ana = world.user("ana")
        ana.registerOk(ana1)
        ana.registerOk(ana2)
        world.registry.forAccount("ana").release(ana2)

        assertEquals(RotateMailInboxKey.Outcome.SOME_TAKEN, ana.rotateOk(ana1, ana2))
        world.assertNames(ana1, ana.current())
        assertEquals(null, world.registry.lookup(ana2))
        assertTrue(world.registry.isTombstoned(ana2))
    }

    @Test
    fun withNoAddresses_onlyTheKeyChanges_andTheNextRegistrationUsesIt() = runTest {
        val world = severalAddressesWorld(backgroundScope)
        val ana = world.user("ana")
        ana.registerOk(ana1)
        ana.clock.nowEpochMs += 1_000
        assertEquals(RotateMailInboxKey.Outcome.ROTATED, ana.rotateOk())
        assertEquals(2, ana.proxy.inboxKeys().size)
        ana.registerOk(ana2)
        world.assertNames(ana2, ana.current())
    }

    @Test
    fun aBadAddressOrTooMany_isRefused_beforeAnyKeyIsMade() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana")
        ana.registerOk(ana1)

        val bad = ana.rotate(ana1, "not an address")
        assertTrue(bad is TResult.Failure<*>, "expected a refusal, got $bad")
        assertEquals(InvalidParameter.Reasons.BAD_FORMAT, (bad.error as InvalidParameter).reason.get())

        val many = ana.rotate(*Array(RotateMailInboxKey.MAX_ADDRESSES + 1) { "a$it@tenshu.example" })
        assertTrue(many is TResult.Failure<*>, "expected a refusal, got $many")
        assertEquals(InvalidParameter.Reasons.OUT_OF_RANGE, (many.error as InvalidParameter).reason.get())

        assertEquals(1, ana.proxy.inboxKeys().size, "a refusal makes no key")
    }

    @Test
    fun withNoMailServer_rotatingIsRefusedAsNotReady() = runTest {
        val proxy = createMailProxy(coroutineScope = backgroundScope)
        val result = environmentFor(proxy).getService<MailService>(MailService.ID).rotateMailInboxKey(listOf(ana1))
        assertTrue(result is TResult.Failure<*>, "expected a refusal, got $result")
        assertEquals(InvalidParameter.Reasons.NOT_READY, (result.error as InvalidParameter).reason.get())
        assertTrue(proxy.inboxKeys().isEmpty())
    }
}
