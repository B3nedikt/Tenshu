package org.tenshu.file.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.TByteArray
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.TList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.proxy.OnDemandResolution
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.Data
import org.tenshu.core.file.File
import org.tenshu.core.file.FilePath
import org.tenshu.core.file.GetStoredThumbnail
import org.tenshu.core.file.Size
import org.tenshu.core.file.ThumbnailMotion
import org.tenshu.core.file.system.EnsureThumbnailClass
import org.tenshu.core.toTString
import org.tenshu.file.impl.BackfillThumbnailClassesImplementation
import org.tenshu.file.test.createFileProxy
import org.tenshu.sync.common.ContentResolvability
import org.tenshu.sync.common.FileContentSyncEmitter
import org.tenshu.sync.common.SyncBlockEmitterHolder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * ⚠⚠ **Mint on view for `MOTION`** (`photos-video-support.md` §17.6). A video uploaded before its device
 * could mint the class had no route to a clip but the backfill — 20 minutes after a desktop Control
 * starts, idle and charging on a phone — so the grid skipped its tile for the whole first session and
 * the device pass read it as "the platform cannot play clips". The rotation now asks
 * `EnsureThumbnailClass` for the clip it missed; this pins what that op may and may not do for it.
 */
class EnsureMotionClassOnViewTest {

    private val video = "/Camera/clip.mp4"
    private val contentId = "content-clip"
    private val clip = ByteArray(4_096) { (it % 241).toByte() }

    @Test
    fun aVideoThisDeviceHoldsIsMintedStoredAndPublished() = runTest {
        val h = harness(held = true)

        val bytes = assertNotNull(h.ensure(), "a held video gets its clip on view")
        assertContentEquals(clip, bytes.get())
        assertEquals(1, h.renders, "rendered once")
        assertEquals(0, h.downloads, "from the bytes already here")
        assertNotNull(h.stored(), "the clip is stored as the motion class")
        assertTrue(File.ThumbnailMotion.id in h.emitter.propertyIds, "and published, so every device gets it")

        h.ensure()
        assertEquals(1, h.renders, "a second ask is served from disk")
    }

    /** ⚠⚠ The rotation asks on every turn it misses: a clip must never cost the original's download. */
    @Test
    fun aVideoThisDeviceDoesNotHoldIsNeverDownloadedForAClip() = runTest {
        val h = harness(held = false)

        assertNull(h.ensure())
        assertEquals(0, h.downloads, "no original is fetched for a clip")
        assertEquals(0, h.renders)
    }

    /**
     * ⚠ And asks the relay nothing: iOS and macOS have no renderer, and the rotation asks for every held
     * video — a pull and a resolvability probe each, for a clip this device can never make.
     */
    @Test
    fun aPlatformWithNoRendererMintsNothingAndAsksTheRelayNothing() = runTest {
        val h = harness(held = true, renderer = null)

        assertNull(h.ensure())
        assertEquals(0, h.renders)
        assertEquals(emptyList(), h.resolver.calls, "no pull")
        assertEquals(0, h.emitter.probes, "no resolvability round trip")
    }

    @Test
    fun aVideoNotHeldAsksTheRelayNothing() = runTest {
        val h = harness(held = false)

        assertNull(h.ensure())
        assertEquals(emptyList(), h.resolver.calls)
        assertEquals(0, h.emitter.probes)
    }

    @Test
    fun aDeclineIsRecordedAndNotRenderedAgain() = runTest {
        val h = harness(held = true, answer = { null })

        assertNull(h.ensure())
        assertNotNull(
            h.proxy.fileDatabase.readBytes(BackfillThumbnailClassesImplementation.thumbnailDeclinePath(contentId, GetStoredThumbnail.CLASS_MOTION)),
            "the decline is recorded, as the backfill's",
        )
        assertNull(h.ensure())
        assertEquals(1, h.renders, "and the next ask is a stat, not another render")
    }

    /** A *not now* (the renderer threw) is not a decline: the next view tries again. */
    @Test
    fun aFailureIsRetriedOnTheNextView() = runTest {
        var fail = true
        val h = harness(held = true, answer = { if (fail) error("not now") else clip })

        assertNull(h.ensure())
        fail = false
        assertNotNull(h.ensure(), "retried, and minted")
        assertEquals(2, h.renders)
    }

    @Test
    fun aClipAnotherDevicePublishedIsServedWithoutRendering() = runTest {
        val h = harness(held = true)
        h.resolver.onResolve = { propertyId -> if (propertyId == File.ThumbnailMotion.id) h.writeStored(clip) }

        assertNotNull(h.ensure())
        assertEquals(0, h.renders, "pulling a published clip beats minting one")
    }

    // ---- harness ----

    private class FakeResolver : OnDemandResolution {
        val calls = mutableListOf<String>()
        var onResolve: (String) -> Unit = {}

        override suspend fun resolve(
            sessionContext: SessionContext,
            entityId: DataId,
            propertyId: String,
            params: TList<Data>?,
        ): TResult<Data?> {
            calls += propertyId
            onResolve(propertyId)
            return TResult.Success.create(sessionContext.context, null)
        }
    }

    private class Recording : FileContentSyncEmitter {
        val propertyIds = mutableListOf<String>()
        var probes = 0
        override suspend fun contentResolvability(targetEntityId: DataId, contentId: String): ContentResolvability {
            probes++
            return ContentResolvability.ABSENT
        }
        override suspend fun emitFileContent(targetEntityId: DataId, propertyId: String, filePath: String): Boolean {
            propertyIds += propertyId
            return true
        }
        override suspend fun shareContentToRealm(contentId: String, targetRealmOwnerId: String, targetPropertyId: String) = true
    }

    private inner class Harness(val proxy: TestProxy, val resolver: FakeResolver, val emitter: Recording) {
        var renders = 0
        val downloads: Int get() = resolver.calls.count { it == File.Data.id }

        fun stored() = proxy.fileDatabase.readBytes(FileBytesPropertyWriter.thumbnailPath(contentId, GetStoredThumbnail.CLASS_MOTION))

        fun writeStored(bytes: ByteArray) =
            proxy.fileDatabase.writeRawByteArray(FileBytesPropertyWriter.thumbnailPath(contentId, GetStoredThumbnail.CLASS_MOTION), bytes)

        suspend fun ensure() =
            proxy.sessionContext.executeAsync<TByteArray?>(
                operationId = EnsureThumbnailClass.ID,
                caller = null,
                params = mapOf(
                    EnsureThumbnailClass.Params.PATH to FilePath.create(proxy.tContext, video),
                    EnsureThumbnailClass.Params.THUMBNAIL_CLASS to GetStoredThumbnail.CLASS_MOTION.toTString(proxy.tContext),
                ),
            )
    }

    private fun kotlinx.coroutines.test.TestScope.harness(
        held: Boolean,
        answer: () -> ByteArray? = { clip },
        renderer: MotionThumbnailRenderer? = MotionThumbnailRenderer { _, _ -> answer() },
    ): Harness {
        val resolver = FakeResolver()
        val emitter = Recording()
        lateinit var harness: Harness
        val counting = renderer?.let { inner -> MotionThumbnailRenderer { bytes, cap -> harness.renders++; inner.render(bytes, cap) } }
        val proxy = createFileProxy(
            backgroundScope,
            deviceId = "device-1",
            onDemandResolution = resolver,
            syncBlockEmitterHolder = SyncBlockEmitterHolder().apply { fileContentEmitter = emitter },
            motionThumbnailRenderer = counting,
        )
        harness = Harness(proxy, resolver, emitter)
        val entity = Entity.create<File>(context = proxy.tContext, composite = File.create(proxy.tContext, video)) {
            set(File.ContentId, contentId)
            set(File.Size, 8_192L)
        }
        proxy.sessionContext.saveData(entity)
        if (held) proxy.fileDatabase.writeRawByteArray(video, ByteArray(8_192) { 3 })
        resolver.onResolve = { propertyId ->
            if (propertyId == File.Data.id) proxy.fileDatabase.writeRawByteArray(video, ByteArray(8_192) { 3 })
        }
        return harness
    }
}
