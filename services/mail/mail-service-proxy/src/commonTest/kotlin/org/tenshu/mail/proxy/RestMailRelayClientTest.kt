package org.tenshu.mail.proxy

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import org.tenshu.mail.common.MailRelayException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What [RestMailRelayClient] puts on the wire for a post, with and without a sending credential. */
class RestMailRelayClientTest {

    private class Server(private val status: HttpStatusCode = HttpStatusCode.OK) {
        val entitlementHeaders = ArrayList<String?>()
        val client = HttpClient(
            MockEngine { request ->
                entitlementHeaders += request.headers["X-Entitlement"]
                respond(content = """{"seq":7}""", status = status)
            }
        )
    }

    /** ⚠⚠ The server answers a post with no token `401`, every time: the request is never made. */
    @Test
    fun withNoToken_nothingIsAskedOfTheServer() = runTest {
        val server = Server()
        val client = RestMailRelayClient("https://mail.test/", server.client) { null }

        assertFalse(client.canPost())
        val refused = assertFailsWith<MailRelayException> { client.post("ab", ByteArray(3)) }

        assertEquals(MailRelayException.Kind.NOT_SIGNED_IN, refused.kind)
        assertEquals(emptyList(), server.entitlementHeaders, "a post went out with no credential")
    }

    @Test
    fun withAToken_thePostCarriesIt() = runTest {
        val server = Server()
        val client = RestMailRelayClient("https://mail.test/", server.client) { "token-1" }

        assertTrue(client.canPost())
        assertEquals(7L, client.post("ab", ByteArray(3)))
        assertEquals(listOf<String?>("token-1"), server.entitlementHeaders)
    }

    /** A token the server refuses is a different thing from having none. */
    @Test
    fun aTokenTheServerRefusesIsNotEntitled() = runTest {
        val server = Server(HttpStatusCode.Unauthorized)
        val client = RestMailRelayClient("https://mail.test/", server.client) { "stale" }

        val refused = assertFailsWith<MailRelayException> { client.post("ab", ByteArray(3)) }

        assertEquals(MailRelayException.Kind.NOT_ENTITLED, refused.kind)
        assertEquals(1, server.entitlementHeaders.size)
    }

    @Test
    fun aCredentialThatCannotBeReadIsATransportFailure() = runTest {
        val server = Server()
        val client = RestMailRelayClient("https://mail.test/", server.client) { error("account server unreachable") }

        assertEquals(MailRelayException.Kind.TRANSPORT, assertFailsWith<MailRelayException> { client.canPost() }.kind)
        assertEquals(MailRelayException.Kind.TRANSPORT, assertFailsWith<MailRelayException> { client.post("ab", ByteArray(3)) }.kind)
        assertEquals(emptyList(), server.entitlementHeaders)
    }
}
