package app.tenshu.photos

import app.tenshu.photos.data.MOTION_MINT_RETRY_MS
import app.tenshu.photos.data.TenshuPhotosRepository
import kotlinx.coroutines.test.runTest
import org.tenshu.core.TResult
import org.tenshu.core.common.DefaultTenshuClient
import org.tenshu.core.common.TenshuEnvironment
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.request.LocalRequestChain
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.system.uploadFile
import org.tenshu.file.client.fileService
import org.tenshu.file.client.fileServiceClientModule
import org.tenshu.file.common.fileServiceCommonModule
import org.tenshu.file.proxy.MotionThumbnailRenderer
import org.tenshu.file.proxy.fileServiceProxyImplementationFactory
import org.tenshu.file.proxy.initFileService
import org.tenshu.photo.client.photoServiceClientModule
import org.tenshu.photo.common.photoServiceCommonModule
import org.tenshu.photo.proxy.initPhotoService
import org.tenshu.photo.proxy.photoServiceProxyImplementationFactory
import org.tenshu.sync.common.ContentResolvability
import org.tenshu.sync.common.FileContentSyncEmitter
import org.tenshu.sync.common.SyncBlockEmitterHolder
import org.tenshu.sync.common.syncServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * ⚠⚠ **The device pass that found this** (`photos-video-support.md` §17.6): a video uploaded from
 * Windows *before* Windows could mint clips never looped. Its only route to a clip was the thumbnail
 * backfill — 20 minutes after Control starts on desktop — and the grid's rotation skipped the tile on
 * every miss, so a freshly started session showed a static grid. The real repository, over a real
 * proxy, must now mint the clip on view for a video this device holds — not on every turn, and not only once a session.
 */
class MotionClipMintOnViewTest {

    private val clip = ByteArray(2_048) { (it % 199).toByte() }

    private class Stack(scope: kotlinx.coroutines.CoroutineScope, renderer: MotionThumbnailRenderer?) {
        var renders = 0
        private val counting = renderer?.let { inner -> MotionThumbnailRenderer { bytes, cap -> renders++; inner.render(bytes, cap) } }
        private val holder = SyncBlockEmitterHolder().apply {
            fileContentEmitter = object : FileContentSyncEmitter {
                override suspend fun contentResolvability(targetEntityId: DataId, contentId: String) = ContentResolvability.ABSENT
                override suspend fun emitFileContent(targetEntityId: DataId, propertyId: String, filePath: String) = true
                override suspend fun shareContentToRealm(contentId: String, targetRealmOwnerId: String, targetPropertyId: String) = true
            }
        }
        val proxy: TestProxy = TestProxy(
            schemaRegistry = createCoreTestRegistry().apply {
                registerConfig(photoServiceCommonModule)
                registerConfig(photoServiceClientModule)
                registerConfig(fileServiceCommonModule)
                registerConfig(fileServiceClientModule)
                registerConfig(syncServiceCommonModule)
            },
            coroutineScope = scope,
            implementationFactoryOverride = { id, proxy ->
                photoServiceProxyImplementationFactory(id, nowEpochMs = { 1_000L })
                    ?: fileServiceProxyImplementationFactory(
                        id,
                        proxy.fileDatabase,
                        syncBlockEmitterHolder = holder,
                        motionThumbnailRenderer = counting,
                    )
            },
        ).also {
            it.sessionContext.initPhotoService()
            it.sessionContext.initFileService()
        }
        val client = DefaultTenshuClient(
            TenshuEnvironment(
                taskExecutor = proxy.localTaskExecutor,
                schemaRegistry = proxy.schemaRegistry,
                tContext = proxy.tContext,
                requestChainFactory = { ctx -> LocalRequestChain(proxy.localTaskExecutor, ctx) },
            ),
        )
        var nowMs = 0L
        val repository = TenshuPhotosRepository(client, clockMs = { 1_000L }, reachability = null, monotonicMs = { nowMs })

        suspend fun seedVideo(name: String) {
            // Uploaded on a device with no renderer *at the time* is the case; here the renderer
            // answers nothing during the upload, so no clip is minted then.
            uploading = true
            assertTrue(client.fileService.defaultFileSystem.uploadFile("/", name, ByteArray(4_096) { 5 }, sourceModifiedAt = 1_000L) is TResult.Success)
            uploading = false
            renders = 0
        }

        var uploading = false
    }

    @Test
    fun aHeldVideoWithNoClipIsMintedOnViewOnce() = runTest {
        lateinit var stack: Stack
        stack = Stack(this, MotionThumbnailRenderer { _, _ -> if (stack.uploading) null else clip })
        stack.seedVideo("clip.mp4")

        assertContentEquals(clip, stack.repository.motionClip("/clip.mp4"), "the missed clip is minted on view")
        assertEquals(1, stack.renders)
        assertContentEquals(clip, stack.repository.motionClip("/clip.mp4"), "and then served as stored")
        assertEquals(1, stack.renders, "rendered once")
    }

    /**
     * A clip the platform declines is not asked for on every turn of the rotation; asked again after
     * the backoff, Control answers from its recorded decline without rendering.
     */
    @Test
    fun aDeclinedClipIsNotReRendered() = runTest {
        val stack = Stack(this, MotionThumbnailRenderer { _, _ -> null })
        stack.seedVideo("clip.mp4")

        repeat(3) { assertNull(stack.repository.motionClip("/clip.mp4")) }
        assertEquals(1, stack.renders, "one ask inside the backoff")
        stack.nowMs += MOTION_MINT_RETRY_MS
        assertNull(stack.repository.motionClip("/clip.mp4"))
        assertEquals(1, stack.renders, "the recorded decline answers, not another render")
    }

    /**
     * ⚠⚠ A *not now* (the render failed — out of memory, a codec stack still starting) is asked again
     * once the backoff has passed: a session-long memo hid the clip for the rest of a desktop session
     * that can last days.
     */
    @Test
    fun aNotNowIsAskedAgainAfterTheBackoff() = runTest {
        lateinit var stack: Stack
        var notNow = true
        stack = Stack(this, MotionThumbnailRenderer { _, _ -> if (stack.uploading) null else if (notNow) error("not now") else clip })
        stack.seedVideo("clip.mp4")

        assertNull(stack.repository.motionClip("/clip.mp4"))
        notNow = false
        assertNull(stack.repository.motionClip("/clip.mp4"), "not inside the backoff")
        assertEquals(1, stack.renders)
        stack.nowMs += MOTION_MINT_RETRY_MS
        assertContentEquals(clip, stack.repository.motionClip("/clip.mp4"), "asked again, and minted")
        assertEquals(2, stack.renders)
    }

    @Test
    fun aPlatformThatCannotMintReadsAsAMissAsBefore() = runTest {
        val stack = Stack(this, renderer = null)
        stack.seedVideo("clip.mp4")

        assertNull(stack.repository.motionClip("/clip.mp4"))
    }
}
