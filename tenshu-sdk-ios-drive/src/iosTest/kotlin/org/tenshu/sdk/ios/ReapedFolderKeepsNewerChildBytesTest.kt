package org.tenshu.sdk.ios

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.proxy.IosFileDatabase
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.File
import org.tenshu.core.file.Folder
import org.tenshu.core.time.HybridLogicalClock
import org.tenshu.file.proxy.FolderMerger
import org.tenshu.file.proxy.initFileService
import org.tenshu.file.test.createFileTestRegistry
import org.tenshu.sync.common.SubtreeReapOrdering
import org.tenshu.sync.common.TombstoneEmitter
import org.tenshu.sync.common.TombstoneEmitterHolder
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * A folder delete reaps what is older than it and **keeps** what was written after it. Both reapers
 * call `deleteFile` on a reaped subfolder's own path, before walking its members, so that call must
 * leave a kept child's bytes on disk: they may be the only copy.
 *
 * Over the real iOS store, because the fixture's in-memory one has no directories to get wrong.
 */
@OptIn(ExperimentalForeignApi::class)
class ReapedFolderKeepsNewerChildBytesTest {

    private val root = "${NSTemporaryDirectory()}ios-reap-test-${Random.nextLong()}"
    private val bytes = IosFileDatabase(root = root)

    @AfterTest
    fun cleanUp() {
        NSFileManager.defaultManager.removeItemAtPath(root, error = null)
    }

    private class Ordering : SubtreeReapOrdering {
        val versions = mutableMapOf<String, HybridLogicalClock>()
        val points = mutableMapOf<String, HybridLogicalClock>()

        private fun key(id: DataId) = (id as DataId.StringDataId).keyValue.get()

        override fun deletionPointOf(dataId: DataId) = points[key(dataId)]
        override fun versionOf(dataId: DataId) = versions[key(dataId)]
        override fun recordReap(dataId: DataId, point: HybridLogicalClock) {
            points[key(dataId)] = point
        }
    }

    private class Emitter(override val reapOrdering: SubtreeReapOrdering) : TombstoneEmitter {
        override fun emit(targetEntityIdHash: String, targetEntityType: String, revokedDeviceId: String?): String? = null
        override fun emit(targetEntityId: DataId, targetEntityType: String, revokedDeviceId: String?): String? = null
    }

    private fun TestProxy.hlc(atMillis: Long) = HybridLogicalClock.create(tContext, atMillis, 0, "device-a")

    private fun TestProxy.id(path: String) =
        DataId.StringDataId.create(context = tContext, type = File.ID, keyValue = path)

    /** `/<top>/sub` from before the delete, holding one older and one newer file with bytes. */
    private suspend fun TestProxy.seed(top: String, ordering: Ordering) {
        executionContext.saveData(Folder.create(tContext, top, files = emptyList()))
        executionContext.saveData(Folder.create(tContext, "$top/sub", files = emptyList()))
        executionContext.saveData(File.create(tContext, "$top/sub/older.bin"))
        executionContext.saveData(File.create(tContext, "$top/sub/newer.bin"))
        bytes.writeRawByteArray("$top/sub/older.bin", byteArrayOf(1))
        bytes.writeRawByteArray("$top/sub/newer.bin", byteArrayOf(2, 3))
        ordering.versions["$top/sub"] = hlc(OLDER)
        ordering.versions["$top/sub/older.bin"] = hlc(OLDER)
        ordering.versions["$top/sub/newer.bin"] = hlc(NEWER)
    }

    private fun TestProxy.assertOnlyTheNewerChildSurvived(top: String) {
        assertNull(database.getData(id("$top/sub")), "fixture: the older subfolder is reaped")
        assertNull(database.getData(id("$top/sub/older.bin")), "fixture: so is its older file")
        assertNull(bytes.readBytes("$top/sub/older.bin"), "and the older file's bytes go with it")
        assertNotNull(database.getData(id("$top/sub/newer.bin")), "fixture: the newer row is kept")
        assertContentEquals(
            byteArrayOf(2, 3),
            bytes.readBytes("$top/sub/newer.bin")?.get(),
            "a kept row's bytes must survive the reap of the folder above it",
        )
    }

    /** The cascade a received folder tombstone runs (`DeletedFolderSubtreeReaper`). */
    @Test
    fun aFolderTombstoneKeepsTheBytesOfANewerChild() = runTest {
        val ordering = Ordering()
        val proxy = TestProxy(schemaRegistry = createFileTestRegistry(), coroutineScope = backgroundScope)
        proxy.executionContext.initFileService(
            tombstoneEmitterHolder = TombstoneEmitterHolder().apply { emitter = Emitter(ordering) },
            fileDatabase = bytes,
        )
        proxy.seed("/bucket", ordering)
        ordering.points["/bucket"] = proxy.hlc(DELETED_AT)

        proxy.executionContext.deleteData(proxy.id("/bucket"), origin = WriteOrigin.SYNC_INGEST)

        proxy.assertOnlyTheNewerChildSurvived("/bucket")
    }

    /** A folder re-created over its tombstone reaps its stale members (`FolderMerger`). */
    @Test
    fun aRecreatedFolderKeepsTheBytesOfANewerChild() = runTest {
        val ordering = Ordering()
        val proxy = TestProxy(schemaRegistry = createFileTestRegistry(), coroutineScope = backgroundScope)
        proxy.executionContext.initFileService(
            tombstoneEmitterHolder = TombstoneEmitterHolder().apply { emitter = Emitter(ordering) },
            fileDatabase = bytes,
        )
        proxy.seed("/recreated", ordering)
        val point = proxy.hlc(DELETED_AT)
        ordering.points["/recreated"] = point
        val folder = assertNotNull(proxy.database.getData(proxy.id("/recreated"), asEntity = true))

        FolderMerger(fileDatabase = bytes)
            .reapMembersDeletedAt(proxy.executionContext, folder, point, ordering)

        proxy.assertOnlyTheNewerChildSurvived("/recreated")
    }

    private companion object {
        const val OLDER = 1_000L
        const val DELETED_AT = 2_000L
        const val NEWER = 3_000L
    }
}
