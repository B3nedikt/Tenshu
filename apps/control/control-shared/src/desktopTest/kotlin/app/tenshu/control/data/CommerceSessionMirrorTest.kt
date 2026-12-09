package app.tenshu.control.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * What [CommercePublisherClient] reports through `onSessionChanged`, which iOS mirrors into the shared Keychain group
 * for a co-resident first-party app's shared-realm allowance (`CommerceSessionBridge`): the token on every sign-in,
 * and `null` on every way the session ends, so a signed-out Control never leaves a live session readable by Drive.
 * Plus [realmAllowanceSessionToken]'s order.
 */
class CommerceSessionMirrorTest {

    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    private fun client(
        storage: InMemorySecureStorageDelegate,
        changes: MutableList<String?>,
        deleteConfirmStatus: HttpStatusCode = HttpStatusCode.OK,
    ) = CommercePublisherClient(
        baseUrl = "http://commerce.test",
        httpClient = HttpClient(
            MockEngine { request ->
                val path = request.url.encodedPath
                when {
                    path.endsWith("/register") -> respond("""{"status":"otp_sent"}""", HttpStatusCode.Accepted, json)
                    path.endsWith("/verify") -> respond("""{"sessionToken":"sess-xyz"}""", HttpStatusCode.OK, json)
                    path.endsWith("/delete/confirm") -> respond("{}", deleteConfirmStatus, json)
                    else -> respond("{}", HttpStatusCode.OK, json)
                }
            },
        ) { install(ContentNegotiation) { json() } },
        ownerIdProvider = { "owner-1" },
        storageDelegate = storage,
        onSessionChanged = { changes += it },
    )

    @Test
    fun a_sign_in_reports_the_new_session() = runTest {
        val changes = mutableListOf<String?>()
        val client = client(InMemorySecureStorageDelegate(), changes)

        client.register("alice@example.com", displayName = null)
        client.verifyOtp("123456")

        assertEquals(listOf<String?>("sess-xyz"), changes)
    }

    @Test
    fun a_sign_out_reports_that_the_session_is_gone() = runTest {
        val changes = mutableListOf<String?>()
        val client = client(InMemorySecureStorageDelegate(), changes)
        client.register("alice@example.com", displayName = null)
        client.verifyOtp("123456")

        client.disconnect()

        assertEquals(listOf("sess-xyz", null), changes)
    }

    @Test
    fun a_deleted_account_reports_that_the_session_is_gone() = runTest {
        val changes = mutableListOf<String?>()
        val client = client(InMemorySecureStorageDelegate(), changes)
        client.register("alice@example.com", displayName = null)
        client.verifyOtp("123456")

        assertEquals(PublisherClient.AccountDeletionResult.Deleted, client.confirmAccountDeletion("123456"))

        assertEquals(null, changes.last())
    }

    @Test
    fun an_unreadable_stored_session_reports_that_there_is_none() {
        val storage = InMemorySecureStorageDelegate().apply { storeSecret(CommercePublisherClient.STORAGE_KEY, "{not json") }
        val changes = mutableListOf<String?>()

        client(storage, changes)

        assertEquals(listOf<String?>(null), changes)
    }

    @Test
    fun rehydrating_a_stored_session_reports_nothing() = runTest {
        val storage = InMemorySecureStorageDelegate()
        client(storage, mutableListOf()).apply {
            register("alice@example.com", displayName = null)
            verifyOtp("123456")
        }
        val changes = mutableListOf<String?>()

        val fresh = client(storage, changes)

        assertEquals("sess-xyz", fresh.currentSessionToken())
        assertEquals(emptyList(), changes, "the iOS wiring publishes a rehydrated session itself, once")
    }

    @Test
    fun the_allowance_uses_this_process_s_own_session_first() {
        val token = realmAllowanceSessionToken(ownSession = { "own" }, bridgedSession = { "bridged" })
        assertEquals("own", token())
    }

    @Test
    fun the_allowance_falls_back_to_the_bridged_session() {
        assertEquals("bridged", realmAllowanceSessionToken(ownSession = { null }, bridgedSession = { "bridged" })())
        assertEquals("bridged", realmAllowanceSessionToken(ownSession = { " " }, bridgedSession = { "bridged" })())
    }

    @Test
    fun no_session_anywhere_is_none() {
        assertNull(realmAllowanceSessionToken(ownSession = { null }, bridgedSession = { "" })())
    }

    // ── who writes and who reads the bridge ───────────────────────────────────

    private class FakeBridge {
        var value: String? = null
        val writes = mutableListOf<String?>()
        fun publish(token: String?) { writes += token; value = token }
    }

    @Test
    fun control_writes_every_session_change() {
        val bridge = FakeBridge()
        val wiring = CommerceSessionWiring(publishesSession = true, publish = bridge::publish, readBridged = { "x" })

        wiring.onSessionChanged("sess-1")
        wiring.onSessionChanged(null)

        assertEquals(listOf("sess-1", null), bridge.writes)
    }

    @Test
    fun control_reconciles_at_start_including_no_session() {
        val bridge = FakeBridge().apply { value = "stale" }
        val wiring = CommerceSessionWiring(publishesSession = true, publish = bridge::publish, readBridged = { bridge.value })

        wiring.afterStart(null)

        assertNull(bridge.value, "a session that ended while nothing listened must not stay readable")
        wiring.afterStart("sess-2")
        assertEquals("sess-2", bridge.value)
    }

    @Test
    fun control_never_reads_the_bridge() {
        val wiring = CommerceSessionWiring(publishesSession = true, publish = {}, readBridged = { "bridged" })
        assertNull(wiring.bridgedSession())
    }

    @Test
    fun a_co_resident_app_never_writes_and_reads_the_bridge() {
        val bridge = FakeBridge().apply { value = "control-session" }
        val wiring = CommerceSessionWiring(publishesSession = false, publish = bridge::publish, readBridged = { bridge.value })

        wiring.onSessionChanged(null)
        wiring.afterStart(null)

        assertEquals(emptyList(), bridge.writes)
        assertEquals("control-session", wiring.bridgedSession())
    }
}
