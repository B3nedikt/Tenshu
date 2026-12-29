@file:OptIn(DelicateCoroutinesApi::class)

package app.tenshu.sdk

import app.tenshu.sdk.internal.FilesPlugin
import app.tenshu.sdk.internal.JsRuntime
import app.tenshu.sdk.internal.RuntimeContext
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.await
import kotlinx.coroutines.promise
import org.tenshu.core.Data
import org.tenshu.core.TResult
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.share.RevokeShareLink
import org.tenshu.core.file.share.Share
import org.tenshu.core.file.share.ShareLink
import org.tenshu.core.file.share.ShareLinkResult
import org.tenshu.core.file.share.shareId
import org.tenshu.core.number.toTInteger
import org.tenshu.core.toTString
import org.tenshu.file.proxy.RootFolderSeed
import org.tenshu.storage.proxy.StorageCapacityHolder
import org.tenshu.sync.common.ShareRelayClient
import kotlin.js.Date
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Share links in the browser go through the relay. ⚠⚠ The file operations take their relay client
 * as an optional argument: without it a link is made and revoked on this browser only, so a new one
 * never opens and a revoked one still does. No relay answers in this suite, so nothing may succeed.
 */
class ShareLinksOnWebTest : SdkRuntimeTest() {

    @Test
    fun aLinkTheRelayNeverGot_isNotHandedOut() = withRealm {
        val path = upload()
        assertNull(Shares.create(path, 0.0, 0).await(), "a link nobody can open")
        assertTrue(Shares.list().await().none { it.filePath == path }, "and no row for it")
    }

    @Test
    fun aLinkTheRelayStillServes_isNotShownAsRevoked() = withRealm {
        val id = "web-test-${stamp()}"
        JsRuntime.sessionContext.saveData(
            Entity.create<Share>(
                context = JsRuntime.sessionContext.context,
                composite = Share.create(
                    context = JsRuntime.sessionContext.context,
                    shareId = id,
                    fileId = "/from-the-phone.jpg",
                    createdAtMillis = 1L,
                    createdOnDeviceId = "a-phone",
                    expiresAtMillis = 0L,
                    maxOpens = 0L,
                    revoked = false,
                ),
            )
        )
        assertEquals(false, Shares.revoke(id).await(), "the relay did not confirm it")
        assertEquals(false, Shares.list().await().single { it.shareId == id }.revoked)
    }

    /** The browser's own wiring with a relay that answers: the file goes up encrypted, and a revoke goes out. */
    @Test
    fun aLinkAndItsRevoke_reachTheRelay() = withRealm {
        val path = upload()
        val relay = RecordingRelay()
        val runtime = object : RuntimeContext by JsRuntime {
            override val shareRelayClient = relay
            // This suite's realm has no storage plan, which is another refusal than the one tested here.
            override val storageCapacityHolder = StorageCapacityHolder()
        }
        val context = JsRuntime.sessionContext.context
        suspend fun run(id: String, params: Map<String, Data>): Data? =
            assertIs<AsyncOperationImplementation>(assertNotNull(assertNotNull(FilesPlugin.operationFactory(runtime))(id)))
                .execute(JsRuntime.sessionContext, null, JsRuntime.sessionContext.implementationFactory, null, params)

        val link = assertIs<ShareLinkResult>(
            run(
                ShareLink.ID,
                mapOf(
                    ShareLink.Params.PATH to path.toTString(context),
                    ShareLink.Params.EXPIRES_AT_MILLIS to 0L.toTInteger(context),
                    ShareLink.Params.MAX_OPENS to 0L.toTInteger(context),
                ),
            ),
        )
        val shareId = link.shareId.get()
        assertEquals(listOf(shareId), relay.created)
        assertEquals(1, relay.chunks.size)
        assertFalse(relay.chunks.single().contentEquals(JsRuntime.fileDatabase.readBytes(path)?.get()), "never the plain bytes")

        run(RevokeShareLink.ID, mapOf(RevokeShareLink.Params.SHARE_ID to shareId.toTString(context)))
        assertEquals(listOf(shareId), relay.deleted)
        assertTrue(Shares.list().await().single { it.shareId == shareId }.revoked)
    }

    private class RecordingRelay : ShareRelayClient {
        val created = mutableListOf<String>()
        val chunks = mutableListOf<ByteArray>()
        val deleted = mutableListOf<String>()
        private fun ok() = TResult.Success.create<Data?>(JsRuntime.tContext, null)
        override suspend fun createShare(descriptor: ShareRelayClient.ShareDescriptor) = ok().also { created += descriptor.shareId }
        override suspend fun putChunk(shareId: String, chunkIndex: Int, ciphertext: ByteArray) = ok().also { chunks += ciphertext }
        override suspend fun deleteShare(shareId: String) = ok().also { deleted += shareId }
    }

    private fun stamp() = "${Date.now().toLong()}-${(0..999_999).random()}"

    private suspend fun upload(): String {
        // The shared runtime outlives its suites, and one of them empties the store.
        RootFolderSeed().run {
            bind(JsRuntime.sessionContext)
            reseed()
        }
        val name = "share-${stamp()}.bin"
        assertTrue(FileSystem.uploadFile("/", name, stamp().encodeToByteArray()).await(), "upload $name")
        return "/$name"
    }

    private fun withRealm(body: suspend () -> Unit) = GlobalScope.promise { inARealm(body) }
}
