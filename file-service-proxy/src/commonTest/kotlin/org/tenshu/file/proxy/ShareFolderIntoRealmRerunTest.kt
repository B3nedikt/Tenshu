package org.tenshu.file.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TBoolean
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TenshuEnvironment
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.DataObserver
import org.tenshu.core.common.proxy.LocalTaskExecutor
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.request.LocalRequestChain
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.File
import org.tenshu.core.file.FileService
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.file.system.FileSystem
import org.tenshu.core.file.system.createFolder
import org.tenshu.core.file.system.replaceFile
import org.tenshu.core.file.system.shareFolderIntoRealm
import org.tenshu.core.file.system.uploadFile
import org.tenshu.file.test.createFileProxy
import org.tenshu.sync.common.ContentResolvability
import org.tenshu.sync.common.EmitWaitResult
import org.tenshu.sync.common.FileContentSyncEmitter
import org.tenshu.sync.common.SyncBlockEmitter
import org.tenshu.sync.common.SyncBlockEmitterHolder
import org.tenshu.sync.common.derivedSharedFileId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * `ShareFolderIntoRealm` run more than once for one folder and realm: after a run that finished, after one that
 * stopped partway, and on two owner devices. Every run must address the same rows, so the realm ends as one clean
 * run leaves it (`docs/proposals/drive-shared-realm-file-model.md` §6, item 3).
 */
class ShareFolderIntoRealmRerunTest {

    private val realm = "realm-owner-1"

    private data class Row(val parent: String, val name: String, val isFolder: Boolean, val contentId: String)

    private fun fileSystem(proxy: TestProxy): FileSystem {
        val executor = LocalTaskExecutor(proxy.executionContext)
        val tenshu = TenshuEnvironment(
            taskExecutor = executor,
            schemaRegistry = proxy.schemaRegistry,
            requestChainFactory = { context -> LocalRequestChain(executor, context) },
            tContext = proxy.tContext,
        )
        return tenshu.getService<FileService>(FileService.ID).defaultFileSystem
    }

    /** `/shared/{a.txt, sub/{b.txt}}`: four rows once shared (the wrapper, a file, a folder, a file in it). */
    private suspend fun tree(fs: FileSystem) {
        assertTrue(fs.createFolder("/shared") is TResult.Success)
        assertTrue(fs.uploadFile("/shared", "a.txt", byteArrayOf(1, 2)) is TResult.Success)
        assertTrue(fs.createFolder("/shared/sub") is TResult.Success)
        assertTrue(fs.uploadFile("/shared/sub", "b.txt", byteArrayOf(3, 4)) is TResult.Success)
    }

    private fun rowId(proxy: TestProxy, fileId: String): DataId.StringDataId =
        DataId.StringDataId.create(proxy.tContext, SharedFile.ID, SharedFile.compositeKey(realm, fileId))

    private fun text(row: Data, field: String): String = when (row) {
        is Entity<*> -> row.getFieldValue<TString>(field).get()
        is Composite -> row.getField<TString>(field).get()
        else -> error("unexpected SharedFile shape: $row")
    }

    private fun stored(proxy: TestProxy, fileId: String): Row? {
        val row = proxy.executionContext.database.getData(rowId(proxy, fileId), asEntity = true) ?: return null
        return Row(
            parent = text(row, SharedFile.Field.PARENT_FILE_ID),
            name = text(row, SharedFile.Field.NAME),
            isFolder = when (row) {
                is Entity<*> -> row.getFieldValue<TBoolean>(SharedFile.Field.IS_FOLDER).get()
                is Composite -> row.getField<TBoolean>(SharedFile.Field.IS_FOLDER).get()
                else -> error("unexpected SharedFile shape: $row")
            },
            contentId = text(row, SharedFile.Field.CONTENT_ID),
        )
    }

    /**
     * Every row of the realm the store holds, by `fileId`: reached through the children arrays from the realm root and
     * from the deleted rows' parent, and read from the row itself. A duplicate is a second id, so it shows here.
     */
    private fun rows(proxy: TestProxy): Map<String, Row> {
        val out = mutableMapOf<String, Row>()
        fun walk(parent: String) {
            val ref = ArrayDatabaseReference(
                arrayId = DataId.EntityPropertyDataId.create(
                    context = proxy.tContext,
                    type = TList.ID,
                    parentEntity = rowId(proxy, parent),
                    propertyId = SharedFile.CHILDREN_RELATION_ID,
                ),
                isEntity = false,
                elementSchemaId = SharedFile.ID,
            )
            for (member in proxy.executionContext.getArrayData(ref)?.toList() ?: emptyList()) {
                val id = text(member, SharedFile.Field.FILE_ID)
                if (id in out) continue
                out[id] = stored(proxy, id) ?: continue
                walk(id)
            }
        }
        walk(SharedFile.ROOT_PARENT)
        walk(SharedFile.REMOVED_PARENT)
        return out
    }

    private fun Map<String, Row>.idOf(name: String): String = entries.single { it.value.name == name }.key

    /** The realm as one clean run over [tree] leaves it: four rows, each at the id derived from its place. */
    private fun assertOneCleanShare(rows: Map<String, Row>) {
        assertEquals(listOf("a.txt", "b.txt", "shared", "sub"), rows.values.map { it.name }.sorted(), "one row per file and folder: $rows")
        val wrapper = rows.idOf("shared")
        val sub = rows.idOf("sub")
        assertEquals(Row(SharedFile.ROOT_PARENT, "shared", true, ""), rows.getValue(wrapper))
        assertEquals(Row(wrapper, "sub", true, ""), rows.getValue(sub))
        assertEquals(wrapper, rows.getValue(rows.idOf("a.txt")).parent)
        assertEquals(sub, rows.getValue(rows.idOf("b.txt")).parent)
        for ((id, row) in rows) {
            assertEquals(
                derivedSharedFileId(realm, row.parent, row.name, row.contentId.takeIf { !row.isFolder }),
                id,
                "${row.name} sits at the id derived from its place",
            )
            if (!row.isFolder) assertTrue(row.contentId.isNotEmpty(), "${row.name} names its content")
        }
    }

    private fun save(proxy: TestProxy, fileId: String, row: Row, origin: WriteOrigin = WriteOrigin.USER) {
        proxy.executionContext.saveData(
            Entity.create<SharedFile>(
                context = proxy.tContext,
                composite = SharedFile.create(
                    context = proxy.tContext,
                    realmId = realm,
                    fileId = fileId,
                    parentFileId = row.parent,
                    name = row.name,
                    isFolder = row.isFolder,
                    contentId = row.contentId,
                ),
            ),
            origin,
        )
    }

    /** Counts the `SharedFile` saves it sees, and throws from the one numbered [failAt] (1-based) while armed. */
    private class RowSaves(private val proxy: TestProxy) : DataObserver {
        var seen = 0
        var failAt: Int? = null

        override fun onDataSaved(data: Data, origin: WriteOrigin) {
            if (proxy.executionContext.getDataId(data)?.type?.get() != SharedFile.ID) return
            seen++
            if (seen == failAt) throw IllegalStateException("the process died while the share's rows were being saved")
        }

        override fun onDataDeleted(dataId: DataId, origin: WriteOrigin) = Unit
    }

    @Test
    fun aSecondRun_addressesTheRowsOfTheFirst() = runTest {
        val proxy = createFileProxy(backgroundScope, deviceId = "device-A")
        val fs = fileSystem(proxy)
        tree(fs)

        assertTrue(fs.shareFolderIntoRealm("/shared", realm) is TResult.Success)
        val first = rows(proxy)
        assertOneCleanShare(first)

        val second = fs.shareFolderIntoRealm("/shared", realm)

        assertTrue(second is TResult.Success, "the second run answered $second")
        assertEquals(first, rows(proxy), "a second run left other rows than the first")
    }

    @Test
    fun aRunThatStoppedPartway_isFinishedByTheNext() = runTest {
        for (savedBeforeTheStop in 1..3) {
            val proxy = createFileProxy(backgroundScope, deviceId = "device-A")
            val fs = fileSystem(proxy)
            tree(fs)
            val saves = RowSaves(proxy).also { proxy.executionContext.proxy.observerRegistry.add(it) }

            saves.failAt = savedBeforeTheStop
            val stopped = fs.shareFolderIntoRealm("/shared", realm)
            assertTrue(stopped is TResult.Failure<*>, "the fixture did not stop the run after $savedBeforeTheStop row(s): $stopped")
            assertEquals(savedBeforeTheStop, saves.seen, "the fixture stopped the run somewhere else")
            saves.failAt = null

            val again = fs.shareFolderIntoRealm("/shared", realm)

            assertTrue(again is TResult.Success, "after $savedBeforeTheStop row(s): the next run answered $again")
            assertOneCleanShare(rows(proxy))
        }
    }

    @Test
    fun twoOwnerDevicesSharingTheSameFolder_writeTheSameRows_andMergeIntoOneTree() = runTest {
        val phone = createFileProxy(backgroundScope, deviceId = "device-A")
        val tablet = createFileProxy(backgroundScope, deviceId = "device-B")
        tree(fileSystem(phone))
        assertTrue(fileSystem(phone).shareFolderIntoRealm("/shared", realm) is TResult.Success)
        val onPhone = rows(phone)

        // The tablet holds the same personal folder (the same files, so the same content ids) and none of the phone's
        // realm rows yet. It shares the folder into the same realm.
        val tabletFs = fileSystem(tablet)
        assertTrue(tabletFs.createFolder("/shared") is TResult.Success)
        assertTrue(tabletFs.createFolder("/shared/sub") is TResult.Success)
        personalFile(tablet, "/shared/a.txt", onPhone.getValue(onPhone.idOf("a.txt")).contentId)
        personalFile(tablet, "/shared/sub/b.txt", onPhone.getValue(onPhone.idOf("b.txt")).contentId)
        assertTrue(tabletFs.shareFolderIntoRealm("/shared", realm) is TResult.Success)
        val onTablet = rows(tablet)

        assertEquals(onPhone, onTablet, "the two devices wrote different rows for one folder")

        // Each device then ingests the other's rows: a row is keyed by its id, so equal ids are one row.
        onTablet.forEach { (id, row) -> save(phone, id, row, WriteOrigin.SYNC_INGEST) }
        onPhone.forEach { (id, row) -> save(tablet, id, row, WriteOrigin.SYNC_INGEST) }
        assertOneCleanShare(rows(phone))
        assertEquals(rows(phone), rows(tablet))
    }

    /** A personal file row with a given content id, as a device holds one that another device uploaded. */
    private fun personalFile(proxy: TestProxy, path: String, contentId: String) {
        proxy.executionContext.saveData(
            Entity.create<File>(
                context = proxy.tContext,
                composite = File.create(proxy.tContext, path),
            ) {
                set(File.ContentId, contentId)
            },
            WriteOrigin.SYNC_INGEST,
        )
    }

    @Test
    fun rowsThatSitAtOtherIds_areWrittenAgainWhereTheyAre() = runTest {
        val proxy = createFileProxy(backgroundScope, deviceId = "device-A")
        val fs = fileSystem(proxy)
        tree(fs)
        // The rows of this folder already in the realm, under ids no derivation gives.
        save(proxy, "w", Row(SharedFile.ROOT_PARENT, "shared", true, ""))
        save(proxy, "a", Row("w", "a.txt", false, "c-old"))
        save(proxy, "s", Row("w", "sub", true, ""))
        save(proxy, "b", Row("s", "b.txt", false, "c-old-b"))

        assertTrue(fs.shareFolderIntoRealm("/shared", realm) is TResult.Success)

        val after = rows(proxy)
        assertEquals(setOf("w", "a", "s", "b"), after.keys, "the run wrote rows beside the ones already there")
        assertEquals("w", after.getValue("a").parent)
        assertNotEquals("c-old", after.getValue("a").contentId, "the row names the file's content as it is now")
    }

    @Test
    fun aFileReplacedBetweenTwoRuns_keepsItsRow() = runTest {
        val proxy = createFileProxy(backgroundScope, deviceId = "device-A")
        val fs = fileSystem(proxy)
        tree(fs)
        assertTrue(fs.shareFolderIntoRealm("/shared", realm) is TResult.Success)
        val before = rows(proxy)
        val file = before.idOf("a.txt")

        assertTrue(fs.replaceFile("/shared", "a.txt", byteArrayOf(9, 9, 9)) is TResult.Success)
        assertTrue(fs.shareFolderIntoRealm("/shared", realm) is TResult.Success)

        val after = rows(proxy)
        assertEquals(before.keys, after.keys, "the replaced file got a second row")
        assertNotEquals(before.getValue(file).contentId, after.getValue(file).contentId, "the row names the new content")
    }

    @Test
    fun aDerivedIdHeldByARowThatMovedAway_isNotWrittenOver() = runTest {
        val proxy = createFileProxy(backgroundScope, deviceId = "device-A")
        val fs = fileSystem(proxy)
        tree(fs)
        assertTrue(fs.shareFolderIntoRealm("/shared", realm) is TResult.Success)
        val before = rows(proxy)
        val moved = before.idOf("a.txt")
        val sub = before.idOf("sub")
        // The live folder moved the row into `sub` and renamed it; `/shared/a.txt` is an identical file added since.
        save(proxy, moved, before.getValue(moved).copy(parent = sub, name = "kept.txt"))

        assertTrue(fs.shareFolderIntoRealm("/shared", realm) is TResult.Success)

        val after = rows(proxy)
        assertEquals(Row(sub, "kept.txt", false, before.getValue(moved).contentId), after.getValue(moved), "the moved row was written over")
        val added = after.idOf("a.txt")
        assertNotEquals(moved, added)
        assertEquals(before.idOf("shared"), after.getValue(added).parent)
        assertEquals(before.size + 1, after.size)

        // And the row it added is the one a further run addresses.
        assertTrue(fs.shareFolderIntoRealm("/shared", realm) is TResult.Success)
        assertEquals(after, rows(proxy))
    }

    @Test
    fun aDeletedRowAtTheDerivedId_isWrittenAgain_notLeftBesideANewOne() = runTest {
        val proxy = createFileProxy(backgroundScope, deviceId = "device-A")
        val fs = fileSystem(proxy)
        tree(fs)
        assertTrue(fs.shareFolderIntoRealm("/shared", realm) is TResult.Success)
        val before = rows(proxy)
        val file = before.idOf("a.txt")
        save(proxy, file, before.getValue(file).copy(parent = SharedFile.REMOVED_PARENT))

        assertTrue(fs.shareFolderIntoRealm("/shared", realm) is TResult.Success)

        assertEquals(before, rows(proxy), "the deleted row was left deleted, or a second row was added for its file")
    }

    /** A run whose rows nobody sealed is followed by one that saves every row again, since only a save sends a row. */
    @Test
    fun aShareWhoseRowsNobodySealed_isSentByRunningItAgain() = runTest {
        var consumerGone = true
        val blocks = object : SyncBlockEmitter {
            override fun emitPropertyBlock(targetEntityId: DataId, propertyId: String, value: Data) = Unit
            override suspend fun awaitEmitIdleResult() = if (consumerGone) EmitWaitResult.ConsumerGone else EmitWaitResult.Sealed
        }
        val content = object : FileContentSyncEmitter {
            override suspend fun contentResolvability(targetEntityId: DataId, contentId: String) = ContentResolvability.RESOLVABLE
            override suspend fun emitFileContent(targetEntityId: DataId, propertyId: String, filePath: String) = true
            override suspend fun shareContentToRealm(contentId: String, targetRealmOwnerId: String, targetPropertyId: String) = true
        }
        val holder = SyncBlockEmitterHolder().apply {
            emitter = blocks
            fileContentEmitter = content
        }
        val proxy = createFileProxy(backgroundScope, deviceId = "device-A", syncBlockEmitterHolder = holder)
        val fs = fileSystem(proxy)
        tree(fs)
        assertTrue(fs.shareFolderIntoRealm("/shared", realm) is TResult.Success)
        val first = rows(proxy)
        val saves = RowSaves(proxy).also { proxy.executionContext.proxy.observerRegistry.add(it) }

        consumerGone = false
        assertTrue(fs.shareFolderIntoRealm("/shared", realm) is TResult.Success)

        assertEquals(first, rows(proxy))
        assertEquals(first.size, saves.seen, "the second run did not save every row again")
    }
}
