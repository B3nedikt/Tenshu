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
import org.tenshu.mail.RegisterMailAddress
import org.tenshu.mail.ReleaseMailAddress
import org.tenshu.mail.common.MailRelayException
import org.tenshu.mail.test.inboxKeys
import org.tenshu.mail.registerMailAddress
import org.tenshu.mail.releaseMailAddress
import org.tenshu.mail.test.FakeInboxRegistry
import org.tenshu.mail.test.MailTestUser
import org.tenshu.mail.test.MailTestWorld
import org.tenshu.mail.test.createMailProxy
import org.tenshu.mail.test.environmentFor

/** The inbox key and its registration (`mail-private-email-service.md` §3.10 *The inbox*). */
class MailInboxKeyTest {

    private suspend fun MailTestUser.register(address: String): TResult<*> =
        environmentFor(proxy).getService<MailService>(MailService.ID).registerMailAddress(address.toTString(proxy.tContext))

    private suspend fun MailTestUser.registerOk(address: String): String {
        val result = register(address)
        assertTrue(result is TResult.Success<*>, "$name: registerMailAddress failed: $result")
        return (result.value as TString).get()
    }

    @Test
    fun theFirstRegistrationMakesTheInboxKey_andTheRegistryNamesIt() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana")
        assertTrue(ana.proxy.inboxKeys().isEmpty())

        assertEquals(RegisterMailAddress.Outcome.REGISTERED, ana.registerOk(" Ana@Tenshu.Example "))

        val key = ana.proxy.inboxKeys().single()
        val registered = assertNotNull(world.registry.lookup("ana@tenshu.example"), "registered lower-cased")
        assertEquals(key.inboxId.get(), registered.inboxId)
        assertEquals(key.keyId.get(), registered.keyId)
        assertContentEquals(key.publicKey.get(), registered.publicKey)
        // The private half opens what the public half seals: a real X25519 pair.
        val sealed = world.crypto.sealToIdentity("hello".encodeToByteArray(), registered.publicKey, "t".encodeToByteArray(), ByteArray(0))
        assertEquals("hello", world.crypto.unsealFromIdentity(sealed, key.privateKey.get(), "t".encodeToByteArray(), ByteArray(0)).decodeToString())
        assertTrue(MailInboxKey.isValidInboxId(key.inboxId.get()))
    }

    /**
     * One address per account (§3.10 *The registry, bound to accounts*): a second claim is refused as
     * `limit`, while registering the held address again, as a key change does, is not a second claim.
     */
    @Test
    fun aSecondAddressIsRefusedAsTheLimit_butTheHeldOneRegistersAgain() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana")
        ana.registerOk("ana@tenshu.example")
        assertEquals(RegisterMailAddress.Outcome.limit("ana@tenshu.example"), ana.registerOk("ana.b@tenshu.example"))
        assertEquals(null, world.registry.lookup("ana.b@tenshu.example"))
        assertEquals(RegisterMailAddress.Outcome.REGISTERED, ana.registerOk("ana@tenshu.example"))
        assertEquals(1, ana.proxy.inboxKeys().size, "one inbox for every address (D13)")
    }

    @Test
    fun theRegistrysOtherRefusalsAreOutcomes() = runTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        assertEquals(RegisterMailAddress.Outcome.RESERVED, ana.registerOk("ad.min@tenshu.example"))
        assertEquals(RegisterMailAddress.Outcome.NOT_ALLOWED, ana.registerOk("ana@elsewhere.example"))
        assertEquals(RegisterMailAddress.Outcome.NOT_ALLOWED, ana.registerOk("ana..b@tenshu.example"))
    }

    @Test
    fun theInboxIdIsRandom_neverTheSameForTwoUsers() = runTest {
        val world = MailTestWorld(backgroundScope)
        world.user("ana").registerOk("ana@tenshu.example")
        world.user("ben").registerOk("ben@tenshu.example")
        assertNotEquals(world.registry.lookup("ana@tenshu.example")!!.inboxId, world.registry.lookup("ben@tenshu.example")!!.inboxId)
    }

    private suspend fun MailTestUser.releaseOk(address: String): String {
        val result = environmentFor(proxy).getService<MailService>(MailService.ID).releaseMailAddress(address.toTString(proxy.tContext))
        assertTrue(result is TResult.Success<*>, "$name: releaseMailAddress failed: $result")
        return (result.value as TString).get()
    }

    /** Released, an address is off the registry; another account's release changes nothing. */
    @Test
    fun aReleasedAddressIsOffTheRegistry_andOnlyItsHoldersReleaseCounts() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana")
        ana.registerOk("ana@tenshu.example")

        assertEquals(ReleaseMailAddress.Outcome.RELEASED, world.user("eve").releaseOk("ana@tenshu.example"))
        assertNotNull(world.registry.lookup("ana@tenshu.example"), "eve's release removes nothing")

        assertEquals(ReleaseMailAddress.Outcome.RELEASED, ana.releaseOk(" Ana@Tenshu.Example "))
        assertEquals(null, world.registry.lookup("ana@tenshu.example"))
        // ⚠⚠ Never another account's; its own again for 30 days.
        assertEquals(RegisterMailAddress.Outcome.TAKEN, world.user("eve").registerOk("ana@tenshu.example"))
        world.registry.nowMs += FakeInboxRegistry.RECLAIM_WINDOW_MS - 1
        assertEquals(RegisterMailAddress.Outcome.REGISTERED, ana.registerOk("ana@tenshu.example"))
        assertEquals(ReleaseMailAddress.Outcome.RELEASED, ana.releaseOk("ana@tenshu.example"))
        world.registry.nowMs += FakeInboxRegistry.RECLAIM_WINDOW_MS
        assertEquals(RegisterMailAddress.Outcome.TAKEN, ana.registerOk("ana@tenshu.example"))
        // Every new address is counted: the first one above, and two more.
        for (name in listOf("ana.b", "ana.c")) {
            assertEquals(RegisterMailAddress.Outcome.REGISTERED, ana.registerOk("$name@tenshu.example"))
            ana.releaseOk("$name@tenshu.example")
        }
        assertEquals(RegisterMailAddress.Outcome.YEARLY_LIMIT, ana.registerOk("ana.d@tenshu.example"))
        // The key stays: mail already sealed to it is still drained.
        assertEquals(1, ana.proxy.inboxKeys().size)

        world.registry.failWith = MailRelayException.Kind.TRANSPORT
        assertEquals(ReleaseMailAddress.Outcome.OFFLINE, ana.releaseOk("ana@tenshu.example"))
        world.registry.failWith = MailRelayException.Kind.NOT_ENTITLED
        assertEquals(ReleaseMailAddress.Outcome.NOT_ENTITLED, ana.releaseOk("ana@tenshu.example"))
        world.registry.failWith = MailRelayException.Kind.NOT_SIGNED_IN
        assertEquals(ReleaseMailAddress.Outcome.NOT_SIGNED_IN, ana.releaseOk("ana@tenshu.example"))
    }

    @Test
    fun anAddressAnotherAccountHolds_isTaken_andStaysTheirs() = runTest {
        val world = MailTestWorld(backgroundScope)
        world.user("ana").registerOk("ana@tenshu.example")
        val before = world.registry.lookup("ana@tenshu.example")!!.inboxId

        assertEquals(RegisterMailAddress.Outcome.TAKEN, world.user("eve").registerOk("ana@tenshu.example"))
        assertEquals(before, world.registry.lookup("ana@tenshu.example")!!.inboxId)
    }

    @Test
    fun aRegistryOutOfReach_isAnOutcome_andTheKeyStaysForTheNextTry() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana")
        world.registry.failWith = MailRelayException.Kind.TRANSPORT
        assertEquals(RegisterMailAddress.Outcome.OFFLINE, ana.registerOk("ana@tenshu.example"))
        world.registry.failWith = MailRelayException.Kind.NOT_SIGNED_IN
        assertEquals(RegisterMailAddress.Outcome.NOT_SIGNED_IN, ana.registerOk("ana@tenshu.example"))
        val key = ana.proxy.inboxKeys().single()

        world.registry.failWith = null
        assertEquals(RegisterMailAddress.Outcome.REGISTERED, ana.registerOk("ana@tenshu.example"))
        assertEquals(key.keyId.get(), ana.proxy.inboxKeys().single().keyId.get())
    }

    @Test
    fun notAnAddress_isRefused() = runTest {
        val ana = MailTestWorld(backgroundScope).user("ana")
        val result = ana.register("not an address")
        assertTrue(result is TResult.Failure<*>, "expected a refusal, got $result")
        assertEquals(InvalidParameter.Reasons.BAD_FORMAT, (result.error as InvalidParameter).reason.get())
    }

    @Test
    fun withNoMailServer_registeringIsRefusedAsNotReady() = runTest {
        val proxy = createMailProxy(coroutineScope = backgroundScope)
        val result = environmentFor(proxy).getService<MailService>(MailService.ID).registerMailAddress("ana@tenshu.example".toTString(proxy.tContext))
        assertTrue(result is TResult.Failure<*>, "expected a refusal, got $result")
        assertEquals(InvalidParameter.Reasons.NOT_READY, (result.error as InvalidParameter).reason.get())
    }

    @Test
    fun theCurrentKeyIsTheNewest_whateverOrderTheRowsArriveIn() {
        val proxy = createMailProxy()
        val ctx = proxy.sessionContext.context
        fun key(id: String, at: Long) = MailInboxKey.create(ctx, id, "0".repeat(31) + id.last(), ByteArray(32) { 1 }, ByteArray(32) { 2 }, at)
        val older = key("000000000000000a", 5)
        val newer = key("000000000000000b", 9)
        val tie = key("000000000000000c", 9)
        assertEquals("000000000000000c", MailInboxKey.currentOf(listOf(newer, older, tie))!!.keyId.get())
        assertEquals("000000000000000c", MailInboxKey.currentOf(listOf(tie, newer, older))!!.keyId.get())
        assertEquals(3, MailInboxKey.inboxIdsOf(listOf(older, newer, tie)).size, "every key's inbox is drained")
    }
}
