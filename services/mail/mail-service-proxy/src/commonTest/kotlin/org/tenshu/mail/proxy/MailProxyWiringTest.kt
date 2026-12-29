package org.tenshu.mail.proxy

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.proxy.InMemoryFileDatabase
import org.tenshu.mail.common.MailInboxRegistration
import org.tenshu.mail.test.MailTestWorld
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** What [mailProxyComponents] hands to each of the mail server's clients. */
class MailProxyWiringTest {

    /**
     * ⚠⚠ The registry gets the token that names the account, a post the ordinary one, and reading the inbox none:
     * exchanged, every registration is refused, and the inbox reader would tell the server who drains it.
     */
    @Test
    fun eachRouteCarriesItsOwnToken() = runTest {
        val seen = ArrayList<Pair<String, String?>>()
        val http = HttpClient(
            MockEngine { request ->
                seen += request.url.encodedPath to request.headers["X-Entitlement"]
                respond("""{"seq":1,"messages":[]}""")
            },
        )
        val transport = assertNotNull(
            mailProxyComponents(
                nowEpochMs = { 0L },
                tombstoneEmitter = null,
                mailServerUrl = "https://mail.test",
                httpClient = http,
                cryptoManager = MailTestWorld(backgroundScope).crypto,
                identityKeyPair = { null },
                entitlementTokenProvider = { "ordinary" },
                addressTokenProvider = { "names-the-account" },
                fileDatabase = InMemoryFileDatabase(),
                shareRelayClient = null,
                shareReader = null,
                syncGate = MailSyncGate(),
                blockEmitterHolder = null,
            ).transport,
        )
        val registry = assertNotNull(transport.inboxRegistry)
        registry.register("ana@tenshu.example", MailInboxRegistration("i", "k", ByteArray(32)))
        registry.release("ana@tenshu.example")
        transport.relayClient.post("ab", ByteArray(3))
        assertNotNull(transport.inboxReader).list("i", 0L)

        assertEquals(listOf("names-the-account", "names-the-account", "ordinary", null), seen.map { it.second }, "$seen")
        assertEquals(listOf("/registry", "/registry/release"), seen.take(2).map { it.first })
    }
}
