package org.tenshu.sync.proxy

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.TestProxy
import kotlin.test.Test
import kotlin.test.assertNull

/** What the client makes of a relay's answer to `POST /sync/realm-member/standing` (`shared-realm-lifecycle.md` §5.1). */
class MemberStandingWireTest {

    private fun relayAnswering(status: HttpStatusCode) = RestSyncRelay(
        baseUrl = "https://relay.example",
        httpClient = HttpClient(MockEngine { respond("", status) }) { install(ContentNegotiation) { json() } },
        context = TestProxy().tContext,
        authTokenProvider = { null },
        ownerIdProvider = { null },
    )

    /**
     * ⚠⚠ A relay from before the route says nothing either way. Reading that as "not revoked" would drop a genuine
     * re-invitation as a leftover grant.
     */
    @Test
    fun aRelayWithoutTheRoute_isUnknown() = runTest {
        assertNull(relayAnswering(HttpStatusCode.NotFound).memberStanding("realm", ByteArray(32)))
    }

    @Test
    fun aFailingRelay_isUnknown() = runTest {
        assertNull(relayAnswering(HttpStatusCode.BadGateway).memberStanding("realm", ByteArray(32)))
    }
}
