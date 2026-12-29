package app.tenshu.mail

import app.tenshu.mail.data.TenshuMailRepository
import app.tenshu.mail.model.AddressAnswer
import app.tenshu.mail.model.AddressRegistration
import app.tenshu.mail.model.MailPreferences
import org.tenshu.core.common.DefaultTenshuClient
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.proxy.InMemoryFileDatabase
import org.tenshu.core.common.security.createDefaultSyncCryptoManager
import org.tenshu.mail.proxy.MailAttachmentStore
import org.tenshu.mail.proxy.MailProxyComponents
import org.tenshu.mail.proxy.MailTransport
import org.tenshu.mail.proxy.initMailService
import org.tenshu.mail.proxy.mailServiceProxyImplementationFactory
import org.tenshu.mail.test.FakeInboxRegistry
import org.tenshu.mail.test.FakeMailRelay
import org.tenshu.mail.test.createMailTestRegistry
import org.tenshu.mail.test.environmentFor
import org.tenshu.preference.client.preferenceService
import org.tenshu.preference.client.preferenceServiceClientModule
import org.tenshu.preference.client.readOnce
import org.tenshu.preference.common.preferenceServiceCommonModule
import org.tenshu.preference.proxy.initPreferenceService
import org.tenshu.preference.proxy.preferenceServiceProxyImplementationFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest
import org.tenshu.mail.common.MailRelayException
import org.tenshu.mail.test.MailTestWorld
import org.tenshu.mail.test.inboxKeys

/**
 * Registering an address to receive internet mail at, through the real repository and the real
 * `RegisterMailAddress` (`mail-private-email-service.md` §3.10 *The inbox*): each answer the
 * operation gives, and its refusal of a host with no mail server, reaches the app as its own outcome.
 */
class MailReceivingAddressTest {

    @Test
    fun aRegisteredAddressNamesTheUsersInboxKey() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana")
        assertEquals(AddressRegistration.REGISTERED, ana.repository().registerAddress("Ana@Tenshu.Example").outcome)
        val registered = assertNotNull(world.registry.lookup("ana@tenshu.example"), "lower-cased, as the edge looks it up")
        val key = ana.proxy.inboxKeys().single()
        assertEquals(key.inboxId.get(), registered.inboxId)
        assertEquals(key.keyId.get(), registered.keyId)
    }

    /** The mail proxy with the real preference service beside it, for user ana. */
    private class WithPreferences {
        val registry = FakeInboxRegistry()
        val crypto = createDefaultSyncCryptoManager()
        val keyPair = crypto.generateKeyPair()
        val files = InMemoryFileDatabase()
        val components = MailProxyComponents(
            nowEpochMs = { 1L },
            transport = MailTransport(FakeMailRelay(), crypto, { keyPair }, inboxRegistry = registry.forAccount("ana")),
            attachments = MailAttachmentStore(fileDatabase = files),
        )
        val proxy = TestProxy(
            schemaRegistry = createMailTestRegistry().apply {
                registerConfig(preferenceServiceCommonModule)
                registerConfig(preferenceServiceClientModule)
            },
            implementationFactoryOverride = { id, _ ->
                mailServiceProxyImplementationFactory(id, components) ?: preferenceServiceProxyImplementationFactory(id)
            },
        ).also {
            it.sessionContext.initMailService { files }
            it.sessionContext.initPreferenceService()
        }
        val client = DefaultTenshuClient(environmentFor(proxy))
        val repository = TenshuMailRepository(client, newMessageId = { "m" })
    }

    /**
     * ⚠ With the real preference service beside the mail service: a registered address is listed
     * as receiving and joins the user's own addresses; a refused one is listed nowhere.
     */
    @Test
    fun aRegisteredAddressIsListedAsReceivingAndAsTheUsers() = runTest {
        val setup = WithPreferences()
        val registry = setup.registry
        val proxy = setup.proxy
        val client = setup.client
        val repository = setup.repository

        assertEquals(AddressRegistration.REGISTERED, repository.registerAddress("Ana@Tenshu.Example").outcome)
        assertEquals(listOf("ana@tenshu.example"), client.preferenceService.readOnce(MailPreferences.ReceivingAddresses))
        assertEquals(listOf("ana@tenshu.example"), client.preferenceService.readOnce(MailPreferences.OwnAddresses))

        registry.forAccount("ben").register("ben@tenshu.example", org.tenshu.mail.common.MailInboxRegistration("i", "k", ByteArray(32)))
        assertEquals(AddressRegistration.LIMIT, repository.registerAddress("ben@tenshu.example").outcome)
        assertEquals(listOf("ana@tenshu.example"), client.preferenceService.readOnce(MailPreferences.ReceivingAddresses), "a refused address is not listed")
        assertEquals(listOf("ana@tenshu.example"), client.preferenceService.readOnce(MailPreferences.OwnAddresses))

        // Rotated: the listed address is registered again, under a new key; the old key stays.
        val old = assertNotNull(registry.lookup("ana@tenshu.example"))
        assertEquals(AddressRegistration.ROTATED, repository.rotateInboxKey())
        val rotated = assertNotNull(registry.lookup("ana@tenshu.example"))
        assertNotEquals(old.keyId, rotated.keyId)
        assertNotEquals(old.inboxId, rotated.inboxId)
        assertEquals(2, proxy.inboxKeys().size)
        assertEquals(rotated.keyId, org.tenshu.mail.MailInboxKey.currentOf(proxy.inboxKeys())!!.keyId.get())
        // Part way, then finished by the next call under the same key.
        registry.failWith = MailRelayException.Kind.TRANSPORT
        assertEquals(AddressRegistration.OFFLINE, repository.rotateInboxKey())
        registry.failWith = null
        assertEquals(AddressRegistration.ROTATED, repository.rotateInboxKey())
        assertEquals(3, proxy.inboxKeys().size)
        assertEquals(org.tenshu.mail.MailInboxKey.currentOf(proxy.inboxKeys())!!.keyId.get(), registry.lookup("ana@tenshu.example")!!.keyId)

        // Released, it no longer receives but is still the user's: what was sent to it is theirs.
        assertEquals(AddressRegistration.RELEASED, repository.releaseAddress("ana@tenshu.example"))
        assertEquals(null, registry.lookup("ana@tenshu.example"))
        assertEquals(emptyList(), client.preferenceService.readOnce(MailPreferences.ReceivingAddresses))
        assertEquals(listOf("ana@tenshu.example"), client.preferenceService.readOnce(MailPreferences.OwnAddresses))
        assertEquals(AddressRegistration.BAD_ADDRESS, repository.releaseAddress("not an address"))

        // Taken back within 30 days it is listed again; later, registering it is refused, and it is not.
        assertEquals(AddressRegistration.REGISTERED, repository.registerAddress("ana@tenshu.example").outcome)
        assertEquals(listOf("ana@tenshu.example"), client.preferenceService.readOnce(MailPreferences.ReceivingAddresses))
        assertEquals(AddressRegistration.RELEASED, repository.releaseAddress("ana@tenshu.example"))
        registry.nowMs += FakeInboxRegistry.RECLAIM_WINDOW_MS
        assertEquals(AddressRegistration.TAKEN, repository.registerAddress("ana@tenshu.example").outcome)
        assertEquals(emptyList(), client.preferenceService.readOnce(MailPreferences.ReceivingAddresses))
    }

    /**
     * ⚠⚠ An account that holds an address this realm's list does not have, after starting fresh or a swap by someone
     * with its token: the refusal names it and moves nothing. Registering it is the user's, and then it can be removed.
     */
    @Test
    fun theAddressTheAccountAlreadyHolds_isNamed_andStaysWhereItIs() = runTest {
        val setup = WithPreferences()
        setup.registry.forAccount("ana").register("ana.b@tenshu.example", org.tenshu.mail.common.MailInboxRegistration("i", "k", ByteArray(32)))

        assertEquals(AddressAnswer(AddressRegistration.LIMIT, "anab@tenshu.example"), setup.repository.registerAddress("new@tenshu.example"))
        assertEquals("i", setup.registry.lookup("ana.b@tenshu.example")!!.inboxId, "not moved without being asked")
        assertEquals(emptyList(), setup.client.preferenceService.readOnce(MailPreferences.ReceivingAddresses))

        assertEquals(AddressRegistration.REGISTERED, setup.repository.registerAddress("anab@tenshu.example").outcome)
        assertEquals(setup.proxy.inboxKeys().single().inboxId.get(), setup.registry.lookup("ana.b@tenshu.example")!!.inboxId)
        assertEquals(AddressRegistration.RELEASED, setup.repository.releaseAddress("anab@tenshu.example"))
        assertNull(setup.registry.lookup("ana.b@tenshu.example"))
    }

    @Test
    fun anAddressAnotherAccountHolds_isTaken() = runTest {
        val world = MailTestWorld(backgroundScope)
        assertEquals(AddressRegistration.REGISTERED, world.user("ben").repository().registerAddress("ana@tenshu.example").outcome)
        assertEquals(AddressRegistration.TAKEN, world.user("ana").repository().registerAddress("ana@tenshu.example").outcome)
    }

    @Test
    fun anAccountRegistersOnlySoManyNewAddressesAYear() = runTest {
        val repository = MailTestWorld(backgroundScope).user("ana").repository()
        for (name in listOf("one", "two", "three")) {
            assertEquals(AddressRegistration.REGISTERED, repository.registerAddress("$name@tenshu.example").outcome)
            repository.releaseAddress("$name@tenshu.example")
        }
        assertEquals(AddressRegistration.YEARLY_LIMIT, repository.registerAddress("four@tenshu.example").outcome)
        assertEquals(AddressRegistration.REGISTERED, repository.registerAddress("three@tenshu.example").outcome)
    }

    @Test
    fun eachRefusalHasItsOwnOutcome() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana").repository()
        world.registry.failWith = MailRelayException.Kind.TRANSPORT
        assertEquals(AddressRegistration.OFFLINE, ana.registerAddress("ana@tenshu.example").outcome)
        world.registry.failWith = MailRelayException.Kind.NOT_ENTITLED
        assertEquals(AddressRegistration.NOT_ENTITLED, ana.registerAddress("ana@tenshu.example").outcome)
        world.registry.failWith = MailRelayException.Kind.NOT_SIGNED_IN
        assertEquals(AddressRegistration.NOT_SIGNED_IN, ana.registerAddress("ana@tenshu.example").outcome)
        world.registry.failWith = null
        assertNull(world.registry.lookup("ana@tenshu.example"))
        assertEquals(AddressRegistration.BAD_ADDRESS, ana.registerAddress("not an address").outcome)
    }

    /** M1b-3's refusals (§3.10 *The registry, bound to accounts*), each its own outcome for the dialog to word. */
    @Test
    fun theRegistrysRulesEachReachTheAppAsTheirOwnOutcome() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana").repository()
        assertEquals(AddressRegistration.RESERVED, ana.registerAddress("Post.Master@tenshu.example").outcome)
        assertEquals(AddressRegistration.NOT_ALLOWED, ana.registerAddress("ana@elsewhere.example").outcome)
        assertEquals(AddressRegistration.NOT_ALLOWED, ana.registerAddress("an@tenshu.example").outcome)
        assertEquals(AddressRegistration.REGISTERED, ana.registerAddress("ana.b@tenshu.example").outcome)
        assertEquals(AddressRegistration.LIMIT, ana.registerAddress("ana.c@tenshu.example").outcome)
        assertEquals(AddressRegistration.TAKEN, world.user("eve").repository().registerAddress("ana_b@tenshu.example").outcome, "a lookalike is the same address")
    }

    /** The domain the dialog offers: `tenshu.me`, unless the shell names the local stack's. */
    @Test
    fun theReceivingDomainIsTenshuMe_byDefault() = runTest {
        val world = MailTestWorld(backgroundScope)
        assertEquals("tenshu.me", world.user("ana").repository().receivingDomain)
    }

    @Test
    fun aHostWithNoMailServer_saysSo() = runTest {
        val world = MailTestWorld(backgroundScope, registryFor = { null })
        assertEquals(AddressRegistration.NO_MAIL_SERVER, world.user("ana").repository().registerAddress("ana@tenshu.example").outcome)
    }

    /** ⚠⚠ With no list to read, nothing rotates: a rotation with no addresses would strand them all on the old key. */
    @Test
    fun withNoReadableList_theKeyIsNotRotated() = runTest {
        val world = MailTestWorld(backgroundScope)
        val ana = world.user("ana")
        assertEquals(AddressRegistration.REGISTERED, ana.repository().registerAddress("ana@tenshu.example").outcome)
        // This proxy has no preference service: the list cannot be read.
        assertEquals(AddressRegistration.FAILED, ana.repository().rotateInboxKey())
        assertEquals(1, ana.proxy.inboxKeys().size)
    }

    /** ⚠⚠ A list that reads as empty (settings not synced yet) rotates nothing: no key is made. */
    @Test
    fun withAnEmptyList_theKeyIsNotRotated() = runTest {
        val setup = WithPreferences()
        assertEquals(AddressRegistration.FAILED, setup.repository.rotateInboxKey())
        assertEquals(0, setup.proxy.inboxKeys().size)
    }
}
