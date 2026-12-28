package org.tenshu.sync.proxy

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import org.tenshu.core.InternalError
import org.tenshu.core.TResult
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.storage.NoStorageError
import org.tenshu.storage.common.storageServiceCommonModule
import org.tenshu.sync.common.ShareRelayClient
import org.tenshu.sync.common.syncServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertIs

/**
 * The relay refuses a share write with `402` when the account has no live storage plan (its
 * entitlement gate). That is a state the user can act on, not a fault: the client reports it as
 * [NoStorageError] so the share sheet can say sharing needs sync. Any other refusal stays internal.
 */
class ShareRelayEntitlementRefusalTest {

    private val context = TestProxy(
        schemaRegistry = createSyntheticTestRegistry().apply {
            registerConfig(syncServiceCommonModule)
            registerConfig(storageServiceCommonModule)
        },
    ).tContext

    private fun relay(status: HttpStatusCode, body: String = """{"error":"entitlement_required"}""") = RestShareRelayClient(
        baseUrl = "https://relay.example",
        httpClient = HttpClient(MockEngine { respond(body, status) }) {
            install(ContentNegotiation) { json() }
        },
        context = context,
        authTokenProvider = { "jwt" },
    )

    private val descriptor = ShareRelayClient.ShareDescriptor(
        shareId = "aB3_-xYz09QwErTyUiOpAs",
        sealedMetaBase64Url = "c2VhbGVk",
        chunkCount = 1,
        chunkHashesBase64Url = emptyList(),
        expiresAtMillis = null,
        maxOpens = null,
    )

    @Test
    fun aShareRefusedForWantOfAPlanIsNoStorage() = runTest {
        val created = relay(HttpStatusCode.PaymentRequired).createShare(descriptor)
        assertIs<NoStorageError>(assertIs<TResult.Failure<*>>(created).error)

        val chunk = relay(HttpStatusCode.PaymentRequired).putChunk(descriptor.shareId, 0, ByteArray(4))
        assertIs<NoStorageError>(assertIs<TResult.Failure<*>>(chunk).error)
    }

    /** The relay serves nothing under an id it does not know, so there is nothing left to revoke. */
    @Test
    fun revokingALinkTheRelayDoesNotHave_isDone() = runTest {
        assertIs<TResult.Success<*>>(relay(HttpStatusCode.NotFound, "Share not found").deleteShare(descriptor.shareId))
    }

    /** ⚠ A 404 from anything else in the way says nothing about the link. */
    @Test
    fun revokeAnsweredByAnythingElse_isAFailure() = runTest {
        assertIs<TResult.Failure<*>>(relay(HttpStatusCode.NotFound, "<html>not here</html>").deleteShare(descriptor.shareId))
        assertIs<TResult.Failure<*>>(relay(HttpStatusCode.Unauthorized, "").deleteShare(descriptor.shareId))
        assertIs<TResult.Failure<*>>(relay(HttpStatusCode.Forbidden, "").deleteShare(descriptor.shareId))
    }

    @Test
    fun anyOtherRefusalStaysInternal() = runTest {
        val created = relay(HttpStatusCode.Forbidden).createShare(descriptor)
        assertIs<InternalError>(assertIs<TResult.Failure<*>>(created).error)

        // A paying account with a stale credential, a member's write, a stopped realm: also 402,
        // none fixed by setting up storage, so each keeps its reason for the error recorder.
        for (reason in listOf("entitlement_invalid", "member_write_refused", "realm_stopped")) {
            val refused = relay(HttpStatusCode.PaymentRequired, """{"error":"$reason"}""").createShare(descriptor)
            assertIs<InternalError>(assertIs<TResult.Failure<*>>(refused).error, reason)
        }
    }
}
