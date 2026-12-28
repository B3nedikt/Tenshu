package org.tenshu.mail.server

import org.tenshu.mail.rotateMailInboxKey
import org.tenshu.mail.RotateMailInboxKey
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.toTString
import org.tenshu.mail.MailService
import org.tenshu.mail.RegisterMailAddress
import org.tenshu.mail.ReleaseMailAddress
import org.tenshu.mail.releaseMailAddress
import org.tenshu.mail.proxy.RestMailInboxClient
import org.tenshu.mail.proxy.RestMailRelayClient
import org.tenshu.mail.test.inboxKeys
import org.tenshu.mail.registerMailAddress
import org.tenshu.core.common.util.nextSecureRandomBytes
import org.tenshu.core.common.util.toHexLower
import org.tenshu.mail.common.InboxEnvelope
import org.tenshu.mail.common.OpenedInboxHeader
import org.tenshu.mail.common.append
import org.tenshu.mail.common.openInboxChunks
import org.tenshu.mail.common.openInboxHeader
import org.tenshu.mail.common.sealInboxDelivery
import org.tenshu.mail.server.inbox.MemoryAddressRegistry
import org.tenshu.mail.server.inbox.MemoryInboxStore
import org.tenshu.mail.testedge.RestMailEdgeClient
import org.tenshu.mail.test.MailTestUser
import org.tenshu.mail.test.MailTestWorld
import org.tenshu.mail.test.environmentFor
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * ⭐ Receiving internet mail through the real server (`mail-private-email-service.md` §3.10): the
 * mail feature service, its real HTTP clients, this server's real routes, real entitlement tokens
 * and real cryptography.
 */
class MailInboxEndToEndTest {

    private val issuer = TestIssuer()
    private val tokens = HashMap<String, String?>()

    private val edgeSecret = "edge-secret-for-tests"

    private fun config() = MailServerConfig(
        devMode = false,
        entitlementIssuerPublicKeyB64 = issuer.publicKeyB64,
        edgeCredentialSha256Hex = EdgeAuth.sha256(edgeSecret.encodeToByteArray()).toHexLower(),
        // ⚠ Never the real domain in a test.
        mailDomain = "tenshu.example",
    )

    private fun ApplicationTestBuilder.world(scope: CoroutineScope): MailTestWorld = MailTestWorld(
        coroutineScope = scope,
        relayFor = { name -> RestMailRelayClient(baseUrl = "", httpClient = client, entitlementTokenProvider = { tokens[name] }) },
        registryFor = { name -> RestMailInboxClient(baseUrl = "", httpClient = client, entitlementTokenProvider = { tokens[name] }) },
        inboxFor = { name -> RestMailInboxClient(baseUrl = "", httpClient = client, entitlementTokenProvider = { tokens[name] }) },
    )

    private fun run(
        registry: MemoryAddressRegistry = MemoryAddressRegistry(),
        inboxStore: MemoryInboxStore = MemoryInboxStore(),
        block: suspend ApplicationTestBuilder.(world: MailTestWorld, registry: MemoryAddressRegistry) -> Unit,
    ) = testApplication {
        application { module(config(), addressRegistry = registry, inboxStore = inboxStore, nowEpochMillis = { TestIssuer.NOW_MS }) }
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            block(world(scope), registry)
        } finally {
            scope.cancel()
        }
    }

    private fun MailTestWorld.account(name: String): MailTestUser {
        tokens[name] = issuer.registryToken(name)
        return user(name)
    }

    private suspend fun MailTestUser.register(address: String): String {
        val result = environmentFor(proxy).getService<MailService>(MailService.ID).registerMailAddress(address.toTString(proxy.tContext))
        assertTrue(result is TResult.Success<*>, "$name: registerMailAddress failed: $result")
        return (result.value as TString).get()
    }

    @Test
    fun aDeviceRegistersItsAddress_andTheRegistryNamesItsInboxKey() = run { world, registry ->
        val ana = world.account("ana")
        assertEquals(RegisterMailAddress.Outcome.REGISTERED, ana.register("ana@tenshu.example"))

        val key = ana.proxy.inboxKeys().single()
        val entry = assertNotNull(registry.lookup("ana@tenshu.example"))
        assertEquals(key.inboxId.get(), entry.inboxId)
        assertEquals(key.keyId.get(), entry.keyId)
        assertContentEquals(key.publicKey.get(), entry.publicKey)
    }

    @Test
    fun anotherAccountCannotTakeTheAddress() = run { world, registry ->
        world.account("ana").register("ana@tenshu.example")
        val held = registry.lookup("ana@tenshu.example")!!.inboxId
        assertEquals(RegisterMailAddress.Outcome.TAKEN, world.account("eve").register("ana@tenshu.example"))
        assertEquals(held, registry.lookup("ana@tenshu.example")!!.inboxId)
    }

    /** The registry's refusals (M1b-3) reach the device as their own outcomes, through the real client. */
    @Test
    fun theRegistrysRefusalsReachTheDevice() = run { world, registry ->
        val ana = world.account("ana")
        assertEquals(RegisterMailAddress.Outcome.RESERVED, ana.register("post.master@tenshu.example"))
        assertEquals(RegisterMailAddress.Outcome.NOT_ALLOWED, ana.register("ana@tenshu.me"))
        assertEquals(RegisterMailAddress.Outcome.NOT_ALLOWED, ana.register("an@tenshu.example"))
        assertEquals(RegisterMailAddress.Outcome.REGISTERED, ana.register("ana.b@tenshu.example"))
        assertEquals(RegisterMailAddress.Outcome.limit("anab@tenshu.example"), ana.register("ana.c@tenshu.example"))
        assertEquals(RegisterMailAddress.Outcome.TAKEN, world.account("eve").register("ana_b@tenshu.example"))

        // Released, never another account's, and for now still the one's that held it.
        val released = environmentFor(ana.proxy).getService<MailService>(MailService.ID).releaseMailAddress("anab@tenshu.example".toTString(ana.proxy.tContext))
        assertEquals(ReleaseMailAddress.Outcome.RELEASED, ((released as TResult.Success<*>).value as TString).get())
        assertNull(registry.lookup("anab@tenshu.example"))
        assertEquals(RegisterMailAddress.Outcome.TAKEN, world.account("ben").register("ana.b@tenshu.example"))
        assertEquals(RegisterMailAddress.Outcome.REGISTERED, ana.register("ana.b@tenshu.example"))
        for (name in listOf("ana.c", "ana.d")) {
            registry.closeAccount("a:account-ana", TestIssuer.NOW_MS)
            assertEquals(RegisterMailAddress.Outcome.REGISTERED, ana.register("$name@tenshu.example"))
        }
        registry.closeAccount("a:account-ana", TestIssuer.NOW_MS)
        assertEquals(RegisterMailAddress.Outcome.YEARLY_LIMIT, ana.register("ana.e@tenshu.example"))
    }

    /**
     * ⚠⚠ The account started fresh: a new realm with an empty list, while its address still names the old realm's inbox.
     * Asking for any address tells the user which one the account has and moves nothing; registering that one moves it.
     */
    @Test
    fun anAccountOnANewRealm_learnsItsAddress_andMovesItOnlyByRegisteringIt() = run { world, registry ->
        val ana = world.account("ana")
        ana.register("ana.b@tenshu.example")
        world.account("ben").register("ben@tenshu.example")
        tokens["fresh"] = issuer.registryToken("ana", ownerId = "owner-ana-2")
        val fresh = world.user("fresh")
        // ⚠ Whatever the name: free, or another account's, which the answer does not say.
        for (name in listOf("other", "ben")) {
            assertEquals(RegisterMailAddress.Outcome.limit("anab@tenshu.example"), fresh.register("$name@tenshu.example"))
        }
        assertEquals(ana.proxy.inboxKeys().single().inboxId.get(), registry.lookup("anab@tenshu.example")!!.inboxId)

        assertEquals(RegisterMailAddress.Outcome.REGISTERED, fresh.register("anab@tenshu.example"))
        assertEquals(fresh.proxy.inboxKeys().single().inboxId.get(), registry.lookup("anab@tenshu.example")!!.inboxId)
    }

    /** ⚠⚠ Through the real server: a rotation on a device that has not synced a *Remove* does not undo it. */
    @Test
    fun aRotationDoesNotTakeARemovedAddressBack() = run { world, registry ->
        val ana = world.account("ana")
        ana.register("ana@tenshu.example")
        val mail = environmentFor(ana.proxy).getService<MailService>(MailService.ID)
        mail.releaseMailAddress("ana@tenshu.example".toTString(ana.proxy.tContext))
        val rotated = mail.rotateMailInboxKey(listOf("ana@tenshu.example"))
        assertEquals(RotateMailInboxKey.Outcome.SOME_TAKEN, ((rotated as TResult.Success<*>).value as TString).get())
        assertNull(registry.lookup("ana@tenshu.example"))
    }

    @Test
    fun aDeviceWithNoSessionCannotRegister() = run { world, registry ->
        val ana = world.user("ana")
        tokens["ana"] = null
        assertEquals(RegisterMailAddress.Outcome.NOT_SIGNED_IN, ana.register("ana@tenshu.example"))
        assertNull(registry.lookup("ana@tenshu.example"))
    }

    @Test
    fun theTestEdgeAppends_andADeviceReadsOpensAndAcks() {
        val store = MemoryInboxStore()
        run(inboxStore = store) { world, _ ->
            val ana = world.account("ana")
            ana.register("ana@tenshu.example")
            val edge = RestMailEdgeClient(baseUrl = "", httpClient = client, credential = edgeSecret)

            // What the edge does once it has accepted a message: look up, seal, stage, commit.
            val registration = assertNotNull(edge.lookup("ana@tenshu.example"))
            val raw = ByteArray(2 * 1024 * 1024 + 99) { (it % 97).toByte() }
            val delivery = sealInboxDelivery(
                crypto = world.crypto,
                raw = raw,
                inboxId = registration.inboxId,
                keyId = registration.keyId,
                publicKey = registration.publicKey,
                envelope = InboxEnvelope(mailFrom = "bob@internet.example", rcptTo = "ana@tenshu.example", dmarc = "pass"),
                arrivedAt = TestIssuer.NOW_MS,
            )
            val seq = edge.append(registration.inboxId, nextSecureRandomBytes(16).toHexLower(), delivery)

            // The device's side, anonymous by inbox id: list, open with its own key, fetch, check.
            val key = ana.proxy.inboxKeys().single()
            val reader = RestMailInboxClient(baseUrl = "", httpClient = client, entitlementTokenProvider = { null })
            val queued = reader.list(key.inboxId.get(), 0).single()
            assertEquals(seq, queued.seq)
            val header = assertIs<OpenedInboxHeader.Opened>(
                openInboxHeader(world.crypto, queued.header, key.inboxId.get()) { id -> key.privateKey.get().takeIf { id == key.keyId.get() } },
            ).header
            assertEquals("bob@internet.example", header.mailFrom)
            assertEquals(3, queued.chunkCount)
            val chunks = (0 until queued.chunkCount).map { reader.chunk(key.inboxId.get(), seq, it) }
            assertContentEquals(raw, openInboxChunks(world.crypto, header, chunks))
            assertNull(reader.chunk(key.inboxId.get(), seq, queued.chunkCount))

            reader.ack(key.inboxId.get(), listOf(seq))
            assertEquals(emptyList(), reader.list(key.inboxId.get(), 0).map { it.seq })
            assertEquals(0 to 0, store.counts(), "the ack deleted the header and its chunks")
        }
    }

    @Test
    fun theEdgeLooksUpNothingForAnUnregisteredAddress() = run { _, _ ->
        assertNull(RestMailEdgeClient(baseUrl = "", httpClient = client, credential = edgeSecret).lookup("nobody@tenshu.example"))
    }
}
