package org.tenshu.sync.proxy

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import org.tenshu.core.TResult
import org.tenshu.core.TenshuException
import org.tenshu.core.common.TestProxy
import org.tenshu.core.time.HybridLogicalClock
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.common.PushOutcome
import org.tenshu.sync.common.syncServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The relay's `403 entitlement_owner_mismatch` is a doomed **push**, like a `402`: the same credential
 * goes out on the next attempt and is refused the same way. Bodies are spelled out here, and the
 * status has no reason phrase, because that is what production's HTTP/2 relay sends.
 */
class EntitlementOwnerMismatchContractTest {

    private val proxy = TestProxy().also { it.schemaRegistry.registerConfig(syncServiceCommonModule) }

    private fun relay(body: String) = RestSyncRelay(
        baseUrl = "https://relay.example",
        httpClient = HttpClient(MockEngine { respond(body, HttpStatusCode(403, "")) }) {
            install(ContentNegotiation) { json() }
        },
        context = proxy.tContext,
        authTokenProvider = { "device-jwt" },
        ownerIdProvider = { "owner" },
    )

    private suspend fun push(body: String): PushOutcome = relay(body).pushEdged(
        SyncBlock.create(
            context = proxy.tContext,
            blockId = "b-1",
            ownerId = "owner",
            hlc = HybridLogicalClock.create(proxy.tContext, 1L, 0L, "device"),
            encryptedPayload = byteArrayOf(1),
            targetEntityIdHash = null,
        ),
        emptyList(),
        emptyList(),
    )

    @Test
    fun aPushRefusedForTheTokensOwnerIsAnEntitlementRejection() = runTest {
        val failed = assertIs<PushOutcome.Failed>(push(MISMATCH))

        assertTrue(TenshuException(failed.error).isEntitlementRejection())
    }

    @Test
    fun anUnrelated403OnAPushIsNot() = runTest {
        val failed = assertIs<PushOutcome.Failed>(push("""{"error":"forbidden"}"""))

        assertFalse(TenshuException(failed.error).isEntitlementRejection())
    }

    /** ⚠ On a grant drop the marker means "create an account", which is wrong for a signed-in user. */
    @Test
    fun aGrantDropRefusedForTheTokensOwnerDoesNotAskForAnAccount() = runTest {
        val failed = assertIs<TResult.Failure<*>>(relay(MISMATCH).dropGrant("address", byteArrayOf(1)))

        assertFalse(TenshuException(failed.error).isEntitlementRejection())
    }

    private companion object {
        const val MISMATCH = """{"error":"entitlement_owner_mismatch"}"""
    }
}
