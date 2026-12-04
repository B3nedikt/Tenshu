package org.tenshu.file.proxy.jvm

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.InvalidParameter
import org.tenshu.core.TString
import org.tenshu.core.TenshuException
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.createTestContext
import org.tenshu.core.common.proxy.JvmFileDatabase
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.entity.getDataIdHash
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.Data
import org.tenshu.core.file.File
import org.tenshu.core.file.Folder
import org.tenshu.core.file.Size
import org.tenshu.core.file.sync.FileSyncPreferences
import org.tenshu.core.file.sync.OrphanedBytesCandidates
import org.tenshu.core.file.system.CreateFolder
import org.tenshu.core.file.system.DeleteFile
import org.tenshu.core.file.system.EvictFileBytes
import org.tenshu.core.file.system.MoveFile
import org.tenshu.core.file.system.MoveNeedsLocalBytesError
import org.tenshu.core.file.system.OfflineKeeper
import org.tenshu.core.file.system.StillSyncingError
import org.tenshu.core.file.system.UploadFile
import org.tenshu.core.file.system.isDotSegmentRefusal
import org.tenshu.core.schema.propertyRef
import org.tenshu.core.time.HybridLogicalClock
import org.tenshu.core.toTByteArray
import org.tenshu.core.toTString
import org.tenshu.file.impl.CreateFolderImplementation
import org.tenshu.file.impl.DeleteFileImplementation
import org.tenshu.file.impl.MoveFileImplementation
import org.tenshu.file.impl.MoveNeedsLocalBytes
import org.tenshu.file.impl.UploadFileImplementation
import org.tenshu.file.impl.folderChildPathsOrNull
import org.tenshu.file.proxy.FileBytesPropertyWriter
import org.tenshu.file.proxy.FolderMerger
import org.tenshu.file.proxy.IngestedDeleteRecorder
import org.tenshu.file.proxy.OrphanedBytesSweep
import org.tenshu.file.proxy.writeOrphanedBytesCandidates
import org.tenshu.file.test.createFileProxy
import org.tenshu.preference.DeviceSetting
import org.tenshu.sync.common.FileContentSyncEmitter
import org.tenshu.sync.common.SubtreeReapOrdering
import org.tenshu.sync.common.SyncBlockEmitterHolder
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `.` and `..` cannot name an item, and a row already stored under such a key stays removable.
 *
 * ⚠⚠ The op tests run on the real [JvmFileDatabase], because the default fake treats a path as an
 * opaque key and so does not exercise the store's own path handling. The background sweeps are wired
 * to the fake, so those tests seed bytes under the literal dot-segment key and assert the sweep never
 * asked the store to touch it.
 */
class DotSegmentPathsTest {

    private val unrelated = byteArrayOf(9, 9)

    private class Harness(val proxy: TestProxy, val store: JvmFileDatabase)

    private fun TestScope.harness(offline: Boolean = false): Harness {
        val proxy = createFileProxy(backgroundScope)
        val store = JvmFileDatabase(Files.createTempDirectory("dot-segments").toFile())
        proxy.additionalImplementations[MoveFile.ID] = MoveFileImplementation(
            fileDatabase = store,
            localBytesGuard = if (offline) {
                { context, source -> MoveNeedsLocalBytes.refuseIfUnsafe(context, store, source, offline = true) }
            } else {
                null
            },
        )
        proxy.additionalImplementations[DeleteFile.ID] = DeleteFileImplementation(store)
        proxy.additionalImplementations[UploadFile.ID] = UploadFileImplementation(store)
        proxy.additionalImplementations[CreateFolder.ID] = CreateFolderImplementation()
        return Harness(proxy, store)
    }

    private suspend fun TestProxy.mkdir(path: String) = executionContext.executeAsync<Data>(
        operationId = CreateFolder.ID,
        caller = null,
        params = mapOf(CreateFolder.Params.PATH to path.toTString(tContext)),
    )

    private suspend fun TestProxy.put(parent: String, name: String, bytes: ByteArray = byteArrayOf(1, 2, 3)) =
        executionContext.executeAsync<Data>(
            operationId = UploadFile.ID,
            caller = null,
            params = mapOf(
                UploadFile.Params.PARENT_PATH to parent.toTString(tContext),
                UploadFile.Params.FILE_NAME to name.toTString(tContext),
                UploadFile.Params.DATA to bytes.toTByteArray(tContext),
            ),
        )

    private suspend fun TestProxy.mv(from: String, to: String) = executionContext.executeAsync<Data>(
        operationId = MoveFile.ID,
        caller = null,
        params = mapOf(
            MoveFile.Params.SOURCE_PATH to from.toTString(tContext),
            MoveFile.Params.TARGET_PATH to to.toTString(tContext),
        ),
    )

    private suspend fun TestProxy.rm(path: String) = executionContext.executeAsync<Data>(
        operationId = DeleteFile.ID,
        caller = null,
        params = mapOf(DeleteFile.Params.PATH to path.toTString(tContext)),
    )

    private fun TestProxy.id(path: String) =
        DataId.StringDataId.create(context = tContext, type = File.ID, keyValue = path)

    private fun TestProxy.row(path: String): Data? = executionContext.database.getData(id(path))

    private fun TestProxy.listing(path: String): List<String> {
        val row = assertNotNull(executionContext.database.getData(id(path), asEntity = true), "no folder at $path")
        return assertNotNull(executionContext.folderChildPathsOrNull(row), "unreadable listing of $path")
    }

    private fun TestProxy.contentIdOf(path: String): String? =
        (executionContext.resolveProperty(assertNotNull(row(path)), propertyRef(File.ContentId.id)) as? TString)?.get()

    /** A file row as an older build could store it: no op would write this key now. */
    private fun TestProxy.storedFile(path: String, contentId: String = "content-of-$path") {
        executionContext.saveData(
            Entity.create<File>(context = tContext, composite = File.create(tContext, path)) {
                set(File.ContentId, contentId)
                set(File.Size, 3L)
            },
        )
    }

    private fun TestProxy.storedFolder(path: String) {
        executionContext.saveData(Folder.create(tContext, path, files = emptyList()))
    }

    private suspend fun assertRefused(block: suspend () -> Unit) {
        val refusal = assertFailsWith<TenshuException> { block() }
        assertTrue(refusal.error is InvalidParameter, "expected InvalidParameter, got ${refusal.error}")
        assertTrue(refusal.error.isDotSegmentRefusal(), "clients recognise it by this predicate")
    }

    @Test
    fun aRenameToADotSegmentIsRefusedBeforeAnythingChanges() = runTest {
        for (name in listOf(".", "..")) for (withBytes in listOf(true, false)) {
            val (proxy, store) = harness().let { it.proxy to it.store }
            proxy.mkdir("/dir")
            proxy.put("/dir", "a.txt")
            if (!withBytes) store.deleteFile("/dir/a.txt")

            assertRefused { proxy.mv("/dir/a.txt", "/dir/$name") }

            val case = "'$name', bytes=$withBytes"
            assertNotNull(proxy.row("/dir/a.txt"), "$case: the row stays")
            assertEquals(listOf("/dir/a.txt"), proxy.listing("/dir"), "$case: and stays listed")
            assertNull(proxy.row("/dir/$name"), "$case: no dot-segment row")
            assertEquals(if (withBytes) 3L else null, store.fileSize("/dir/a.txt"), "$case: bytes untouched")
        }
    }

    @Test
    fun aRenameToADotSegmentAtTheRootIsRefused() = runTest {
        for (name in listOf(".", "..")) {
            val h = harness()
            h.proxy.put("/", "a.txt")

            assertRefused { h.proxy.mv("/a.txt", "/$name") }

            assertEquals(listOf("/a.txt"), h.proxy.listing("/"))
            assertEquals(3L, h.store.fileSize("/a.txt"))
        }
    }

    @Test
    fun aFolderRenameToDotDotLeavesOtherFilesAlone() = runTest {
        val h = harness()
        h.proxy.mkdir("/dir")
        h.proxy.mkdir("/dir/sub")
        h.proxy.put("/dir/sub", "c.txt")
        h.proxy.put("/", "c.txt", unrelated)

        assertRefused { h.proxy.mv("/dir/sub", "/dir/..") }

        assertContentEquals(unrelated, h.store.readBytes("/c.txt")?.get())
        assertEquals(listOf("/dir/sub/c.txt"), h.proxy.listing("/dir/sub"))
    }

    @Test
    fun createFolderRefusesADotSegment() = runTest {
        val h = harness()
        h.proxy.mkdir("/dir")
        for (path in listOf("/.", "/..", "/dir/.", "/dir/..", "/dir/../other")) {
            assertRefused { h.proxy.mkdir(path) }
            assertNull(h.proxy.row(path), path)
        }
    }

    @Test
    fun uploadRefusesADotSegmentInTheNameOrTheParent() = runTest {
        val h = harness()
        h.proxy.mkdir("/dir")
        h.proxy.put("/", "c.txt", unrelated)

        for ((parent, name) in listOf("/dir" to ".", "/dir" to "..", "/" to "..", "/dir/.." to "c.txt")) {
            assertRefused { h.proxy.put(parent, name) }
        }

        assertEquals(listOf("/c.txt", "/dir").sorted(), h.proxy.listing("/").sorted())
        assertContentEquals(unrelated, h.store.readBytes("/c.txt")?.get())
    }

    @Test
    fun anOverwriteOfAStoredDotSegmentRowLeavesOtherFilesAlone() = runTest {
        val h = harness()
        h.proxy.mkdir("/dir")
        h.proxy.put("/", "c.txt", unrelated)
        h.proxy.storedFolder("/dir/..")
        h.proxy.storedFile("/dir/../c.txt")

        assertRefused {
            UploadFileImplementation(h.store).uploadFile(
                executionContext = h.proxy.executionContext,
                parentPath = "/dir/..",
                fileName = "c.txt",
                data = byteArrayOf(7),
                replaceExisting = true,
            )
        }

        assertContentEquals(unrelated, h.store.readBytes("/c.txt")?.get())
    }

    @Test
    fun aStoredDotSegmentFileCanBeDeletedLeavingOtherFilesAlone() = runTest {
        val h = harness()
        h.proxy.mkdir("/dir")
        h.proxy.put("/", "c.txt", unrelated)
        h.proxy.storedFolder("/dir/..")
        h.proxy.storedFile("/dir/../c.txt")

        h.proxy.rm("/dir/../c.txt")

        assertNull(h.proxy.row("/dir/../c.txt"))
        assertContentEquals(unrelated, h.store.readBytes("/c.txt")?.get())
    }

    @Test
    fun aStoredDotSegmentFolderCanBeDeletedWithItsChildren() = runTest {
        val h = harness()
        h.proxy.mkdir("/dir")
        h.proxy.put("/", "c.txt", unrelated)
        h.proxy.storedFolder("/dir/..")
        h.proxy.storedFile("/dir/../c.txt")

        h.proxy.rm("/dir/..")

        assertNull(h.proxy.row("/dir/.."))
        assertNull(h.proxy.row("/dir/../c.txt"))
        assertEquals(emptyList(), h.proxy.listing("/dir"))
        assertContentEquals(unrelated, h.store.readBytes("/c.txt")?.get())
    }

    @Test
    fun aStoredDotDotRowAtTheRootCanBeDeleted() = runTest {
        val h = harness()
        h.proxy.storedFile("/..")

        h.proxy.rm("/..")

        assertNull(h.proxy.row("/.."))
        assertEquals(emptyList(), h.proxy.listing("/"))
    }

    @Test
    fun aStoredDotSegmentRowCanBeRenamedToARealNameKeepingItsContent() = runTest {
        for (legacy in listOf("/..", "/dir/..", "/dir/.")) {
            val h = harness()
            h.proxy.mkdir("/dir")
            h.proxy.storedFile(legacy, contentId = "kept")
            val parent = legacy.substringBeforeLast('/').ifEmpty { "/" }
            val fixed = "${parent.trimEnd('/')}/fixed.txt"

            h.proxy.mv(legacy, fixed)

            assertNull(h.proxy.row(legacy), legacy)
            assertEquals("kept", h.proxy.contentIdOf(fixed), legacy)
            assertTrue(fixed in h.proxy.listing(parent), legacy)
        }
    }

    @Test
    fun renamingAStoredRowOutLeavesOtherFilesAlone() = runTest {
        val h = harness()
        h.proxy.mkdir("/dir")
        h.proxy.put("/", "c.txt", unrelated)
        h.proxy.storedFolder("/dir/..")
        h.proxy.storedFile("/dir/../c.txt", contentId = "kept")

        h.proxy.mv("/dir/..", "/dir/rescued")

        assertEquals("kept", h.proxy.contentIdOf("/dir/rescued/c.txt"))
        assertContentEquals(unrelated, h.store.readBytes("/c.txt")?.get(), "the other file keeps its bytes")
        assertNull(h.store.fileSize("/dir/rescued/c.txt"), "the rescued row fetches its own by contentId")
    }

    @Test
    fun aFolderHoldingADotSegmentChildIsRefusedBeforeAnyChildMoves() = runTest {
        val h = harness()
        h.proxy.mkdir("/dir")
        h.proxy.put("/dir", "a.txt")
        h.proxy.storedFile("/dir/..")

        assertRefused { h.proxy.mv("/dir", "/moved") }

        assertNotNull(h.proxy.row("/dir/a.txt"), "nothing moved")
        assertNull(h.proxy.row("/moved"), "not even the destination folder")
        assertEquals(3L, h.store.fileSize("/dir/a.txt"))
    }

    @Test
    fun anOfflineMoveCountsNoBytesForADotSegmentRow() = runTest {
        val h = harness(offline = true)
        h.proxy.mkdir("/dir")
        h.proxy.put("/", "c.txt", unrelated)
        h.proxy.storedFolder("/dir/..")
        h.proxy.storedFile("/dir/../c.txt")

        val refusal = assertFailsWith<TenshuException> { h.proxy.mv("/dir/../c.txt", "/dir/c.txt") }

        assertTrue(refusal.error is MoveNeedsLocalBytesError, "got ${refusal.error}")
    }

    @Test
    fun aPropertyWriteForADotSegmentRowStoresNothing() = runTest {
        val h = harness()
        h.proxy.mkdir("/dir")
        h.proxy.put("/", "c.txt", unrelated)
        h.proxy.storedFolder("/dir/..")
        h.proxy.storedFile("/dir/../c.txt")
        val writer = FileBytesPropertyWriter(h.store)

        writer.write(
            h.proxy.executionContext,
            h.proxy.id("/dir/../c.txt"),
            File.Data.id,
            byteArrayOf(7).toTByteArray(h.proxy.tContext),
        )

        assertContentEquals(unrelated, h.store.readBytes("/c.txt")?.get())
    }

    /**
     * ⚠⚠ The revive path reads a null path as "no local bytes" and retires the row, so a dot-segment
     * row must keep answering with its path even though nothing may be written there.
     */
    @Test
    fun aDotSegmentRowStillReportsItsPath() = runTest {
        val h = harness()
        h.proxy.mkdir("/dir")
        h.proxy.storedFile("/dir/..")

        assertEquals(
            "/dir/..",
            FileBytesPropertyWriter(h.store)
                .resolveExternalPath(h.proxy.executionContext, h.proxy.id("/dir/.."), File.Data.id),
        )
    }

    @Test
    fun aBackslashDotSegmentIsRefusedEverywhere() = runTest {
        val h = harness()
        h.proxy.mkdir("/dir")
        h.proxy.put("/dir", "a.txt")
        val name = "x\\..\\..\\c.txt"

        assertRefused { h.proxy.mv("/dir/a.txt", "/dir/$name") }
        assertRefused { h.proxy.mkdir("/dir/$name") }
        assertRefused { h.proxy.put("/dir", name) }

        assertEquals(listOf("/dir/a.txt"), h.proxy.listing("/dir"))
    }

    @Test
    fun aBackslashInAnOrdinaryNameIsAccepted() = runTest {
        val h = harness()
        h.proxy.put("/", "a\\b.txt")

        assertNotNull(h.proxy.row("/a\\b.txt"))
    }

    /** Through the production factory, so a dropped wiring of the emitter goes red here. */
    @Test
    fun aDotSegmentRowWithAQueuedUploadCannotBeRenamedOutUntilItDrains() = runTest {
        val emitter = QueuedEmitter()
        val proxy = createFileProxy(
            backgroundScope,
            syncBlockEmitterHolder = SyncBlockEmitterHolder().apply { fileContentEmitter = emitter },
        )
        proxy.storedFolder("/dir")
        proxy.storedFile("/dir/..", contentId = "only-copy")
        emitter.queued += proxy.id("/dir/..").getDataIdHash().toString()

        val refusal = assertFailsWith<TenshuException> { proxy.mv("/dir/..", "/dir/fixed.txt") }

        assertTrue(refusal.error is StillSyncingError, "got ${refusal.error}")
        assertNotNull(proxy.row("/dir/.."), "the row stays where its journal entry names it")
        assertNull(proxy.row("/dir/fixed.txt"))

        emitter.queued.clear()
        proxy.mv("/dir/..", "/dir/fixed.txt")

        assertEquals("only-copy", proxy.contentIdOf("/dir/fixed.txt"))
    }

    private class QueuedEmitter : FileContentSyncEmitter {
        val queued = mutableSetOf<String>()

        override suspend fun emitFileContent(targetEntityId: DataId, propertyId: String, filePath: String) = true

        override suspend fun shareContentToRealm(
            contentId: String,
            targetRealmOwnerId: String,
            targetPropertyId: String,
        ) = true

        override suspend fun hasQueuedContentFor(targetEntityId: DataId, propertyId: String) =
            propertyId == File.Data.id && targetEntityId.getDataIdHash().toString() in queued
    }

    @Test
    fun deletingADotSegmentRowNotesItsCanonicalPathForTheOrphanSweep() {
        val recorded = mutableListOf<String>()
        val observer = IngestedDeleteRecorder { recorded += it }
        val context = createTestContext(createCoreTestRegistry())
        fun id(path: String) = DataId.StringDataId.create(context = context, type = File.ID, keyValue = path)

        observer.onDataDeleted(id("/a/../c.txt"), WriteOrigin.USER)
        observer.onDataDeleted(id("/a/./d.txt"), WriteOrigin.SYNC_INGEST)
        // Nothing a file can be: the root, above it, or a platform-dependent separator.
        observer.onDataDeleted(id("/a/.."), WriteOrigin.USER)
        observer.onDataDeleted(id("/.."), WriteOrigin.USER)
        observer.onDataDeleted(id("/a\\..\\c.txt"), WriteOrigin.USER)
        // An ordinary local delete already dropped its own bytes.
        observer.onDataDeleted(id("/plain.txt"), WriteOrigin.USER)

        assertEquals(listOf("/c.txt", "/a/d.txt"), recorded)
    }

    @Test
    fun evictingADotSegmentRowDropsNoBytes() = runTest {
        val proxy = createFileProxy(backgroundScope)
        proxy.storedFile("/..")
        proxy.fileDatabase.writeRawByteArray("/..", byteArrayOf(1))

        proxy.executionContext.executeAsync<Data>(
            operationId = EvictFileBytes.ID,
            caller = null,
            params = mapOf(EvictFileBytes.Params.PATH to "/..".toTString(proxy.tContext)),
        )

        assertNotNull(proxy.fileDatabase.readBytes("/.."))
    }

    @Test
    fun theKeeperNeitherCountsNorEvictsADotSegmentRow() = runTest {
        val device = "test-device"
        val proxy = createFileProxy(backgroundScope, deviceId = device)
        proxy.put("/", "real.bin")
        proxy.storedFile("/..")
        proxy.fileDatabase.writeRawByteArray("/..", byteArrayOf(1, 2, 3, 4))
        proxy.executionContext.saveData(
            Entity.create<DeviceSetting>(
                context = proxy.tContext,
                composite = DeviceSetting.create(
                    context = proxy.tContext,
                    deviceId = device,
                    preferenceId = FileSyncPreferences.MaxLocalBytes.id,
                    value = FileSyncPreferences.MaxLocalBytes.adapter.toData(1L, proxy.tContext),
                ),
            ),
        )

        proxy.executionContext.executeAsync<Data>(operationId = OfflineKeeper.ID, caller = null, params = null)

        assertNull(proxy.fileDatabase.fileSize("/real.bin"), "the sweep ran")
        assertNotNull(proxy.fileDatabase.readBytes("/.."), "and left this key alone")
    }

    @Test
    fun aPeersFolderDeleteDropsNoBytesForADotSegmentChild() = runTest {
        val proxy = createFileProxy(backgroundScope)
        proxy.storedFolder("/bucket")
        proxy.storedFile("/bucket/..")
        proxy.storedFile("/bucket/real.bin")
        proxy.fileDatabase.writeRawByteArray("/bucket/..", byteArrayOf(1))
        proxy.fileDatabase.writeRawByteArray("/bucket/real.bin", byteArrayOf(2))

        proxy.executionContext.deleteData(proxy.id("/bucket"), origin = WriteOrigin.SYNC_INGEST)

        assertNull(proxy.row("/bucket/.."), "the row is reaped")
        assertNull(proxy.fileDatabase.readBytes("/bucket/real.bin"), "the sweep ran")
        assertNotNull(proxy.fileDatabase.readBytes("/bucket/.."), "and asked the store for nothing here")
    }

    @Test
    fun aRecreatedFoldersReapDropsNoBytesForADotSegmentMember() = runTest {
        val proxy = createFileProxy(backgroundScope)
        proxy.storedFolder("/bucket")
        proxy.storedFile("/bucket/..")
        proxy.storedFile("/bucket/real.bin")
        proxy.fileDatabase.writeRawByteArray("/bucket/..", byteArrayOf(1))
        proxy.fileDatabase.writeRawByteArray("/bucket/real.bin", byteArrayOf(2))
        val before = HybridLogicalClock.create(proxy.tContext, 1, 0, "a")
        val point = HybridLogicalClock.create(proxy.tContext, 2, 0, "a")
        val ordering = object : SubtreeReapOrdering {
            override fun deletionPointOf(dataId: DataId): HybridLogicalClock? = null
            override fun versionOf(dataId: DataId): HybridLogicalClock = before
            override fun recordReap(dataId: DataId, point: HybridLogicalClock) = Unit
        }

        FolderMerger(proxy.fileDatabase).reapMembersDeletedAt(
            proxy.executionContext,
            assertNotNull(proxy.executionContext.database.getData(proxy.id("/bucket"), asEntity = true)),
            point,
            ordering,
        )

        assertNull(proxy.row("/bucket/.."), "the row is reaped")
        assertNull(proxy.fileDatabase.readBytes("/bucket/real.bin"), "the reap ran")
        assertNotNull(proxy.fileDatabase.readBytes("/bucket/.."), "and asked the store for nothing here")
    }

    @Test
    fun theOrphanSweepForgetsADotSegmentPathWithoutDroppingBytes() = runTest {
        val device = "test-device"
        val proxy = createFileProxy(backgroundScope, deviceId = device)
        proxy.fileDatabase.writeRawByteArray("/x/../c.txt", byteArrayOf(1))
        proxy.executionContext.writeOrphanedBytesCandidates(
            device,
            listOf(OrphanedBytesCandidates.Entry("/x/../c.txt", removedAtMs = 0L)),
        )

        val outcome = OrphanedBytesSweep(
            executionContext = proxy.executionContext,
            fileDatabase = proxy.fileDatabase,
            deviceId = { device },
            now = { Long.MAX_VALUE / 2 },
            isOwed = { false },
        ).run()

        assertEquals(0, outcome.dropped)
        assertEquals(0, outcome.kept, "forgotten, so it is not re-decided on every pass")
        assertNotNull(proxy.fileDatabase.readBytes("/x/../c.txt"))
    }
}
