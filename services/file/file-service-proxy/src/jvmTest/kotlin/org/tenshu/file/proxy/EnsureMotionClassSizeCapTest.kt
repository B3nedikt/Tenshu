package org.tenshu.file.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.TByteArray
import org.tenshu.core.collection.list.TList
import org.tenshu.core.Data
import org.tenshu.core.TResult
import org.tenshu.core.common.proxy.OnDemandResolution
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.File
import org.tenshu.core.file.FilePath
import org.tenshu.core.file.GetStoredThumbnail
import org.tenshu.core.file.Size
import org.tenshu.core.file.system.EnsureThumbnailClass
import org.tenshu.core.toTString
import org.tenshu.file.impl.BackfillThumbnailClassesImplementation
import org.tenshu.file.impl.EnsureThumbnailClassImplementation
import org.tenshu.file.test.createFileProxy
import org.tenshu.sync.common.ContentResolvability
import org.tenshu.sync.common.FileContentSyncEmitter
import org.tenshu.sync.common.SyncBlockEmitterHolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * ⚠⚠ The on-view `MOTION` mint's source-size cap (`photos-video-support.md` §17.6). The renderer takes
 * the whole video as one array, so without it a 1.5 GB phone recording scrolled past was an
 * `OutOfMemoryError` in Control. Above the cap is *not now* — nothing read, nothing rendered, and no
 * decline recorded, so the backfill still mints the clip.
 *
 * JVM only: the fixture is a held file one byte over 64 MiB.
 */
class EnsureMotionClassSizeCapTest {

    private val video = "/Camera/long.mp4"
    private val contentId = "content-long"

    @Test
    fun aHeldVideoOverTheCapIsNotNowNotADecline() = runTest {
        var renders = 0
        val resolves = mutableListOf<String>()
        val proxy = createFileProxy(
            backgroundScope,
            deviceId = "device-1",
            onDemandResolution = object : OnDemandResolution {
                override suspend fun resolve(
                    sessionContext: SessionContext,
                    entityId: DataId,
                    propertyId: String,
                    params: TList<Data>?,
                ): TResult<Data?> {
                    resolves += propertyId
                    return TResult.Success.create(sessionContext.context, null)
                }
            },
            syncBlockEmitterHolder = SyncBlockEmitterHolder().apply {
                fileContentEmitter = object : FileContentSyncEmitter {
                    override suspend fun contentResolvability(targetEntityId: DataId, contentId: String) = ContentResolvability.ABSENT
                    override suspend fun emitFileContent(targetEntityId: DataId, propertyId: String, filePath: String) = true
                    override suspend fun shareContentToRealm(contentId: String, targetRealmOwnerId: String, targetPropertyId: String) = true
                }
            },
            motionThumbnailRenderer = MotionThumbnailRenderer { _, _ -> renders++; ByteArray(1_024) { 1 } },
        )
        val size = EnsureThumbnailClassImplementation.MAX_HELD_VIDEO_BYTES_FOR_A_VIEW_CLIP + 1
        proxy.sessionContext.saveData(
            Entity.create<File>(context = proxy.tContext, composite = File.create(proxy.tContext, video)) {
                set(File.ContentId, contentId)
                set(File.Size, size)
            },
        )
        proxy.fileDatabase.writeRawByteArray(video, ByteArray(size.toInt()))

        val answer = proxy.sessionContext.executeAsync<TByteArray?>(
            operationId = EnsureThumbnailClass.ID,
            caller = null,
            params = mapOf(
                EnsureThumbnailClass.Params.PATH to FilePath.create(proxy.tContext, video),
                EnsureThumbnailClass.Params.THUMBNAIL_CLASS to GetStoredThumbnail.CLASS_MOTION.toTString(proxy.tContext),
            ),
        )

        assertNull(answer)
        assertEquals(0, renders, "never read into memory, never rendered")
        assertEquals(emptyList(), resolves, "and the relay is not asked either")
        assertNull(
            proxy.fileDatabase.readBytes(BackfillThumbnailClassesImplementation.thumbnailDeclinePath(contentId, GetStoredThumbnail.CLASS_MOTION)),
            "no decline: the backfill still owns this clip",
        )
        assertNotNull(proxy.fileDatabase.fileSize(video))
    }
}
