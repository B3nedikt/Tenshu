package org.tenshu.file.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.InvalidParameter
import org.tenshu.core.TenshuException
import org.tenshu.core.common.TestProxy
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.entity.getDataIdHash
import org.tenshu.core.file.File
import org.tenshu.core.file.Folder
import org.tenshu.core.file.TRASH_ROOT
import org.tenshu.core.file.system.CreateFolder
import org.tenshu.core.file.system.DeleteFile
import org.tenshu.core.file.system.MoveFile
import org.tenshu.core.file.system.ReplaceFile
import org.tenshu.core.file.system.UploadFile
import org.tenshu.core.id
import org.tenshu.core.toTByteArray
import org.tenshu.core.toTString
import org.tenshu.file.test.createFileProxy
import org.tenshu.sync.common.TombstoneEmitter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The root folder `/` is never deleted, moved, renamed or replaced, whatever a caller passes.
 *
 * ⚠⚠ Why it matters beyond this device: a delete or a move of `/` emits a tombstone for it, and sync's
 * container gate refuses every file block older than a tombstone on one of its ancestors. `/` is an
 * ancestor of everything, so one such tombstone empties the library on every peer and keeps a joining
 * device from ever receiving it. The ops are the guard for every caller; no client is trusted to
 * withhold the path.
 *
 * A path is a row's key exactly as written, with no normalisation: `""` and `//` are other keys than
 * `/`. The ops refuse those too, since a path with no name in it can name nothing else. A dot-segment
 * spelling (`/.`) stays an ordinary key, because a row stored under one must remain removable; the
 * tests pin that it never reaches the root's row.
 */
class RootFolderIsPermanentTest {

    private class RecordingEmitter : TombstoneEmitter {
        val targets = mutableListOf<String>()

        override fun emit(targetEntityId: DataId, targetEntityType: String, revokedDeviceId: String?): String? =
            emit(targetEntityId.getDataIdHash().toString(), targetEntityType, revokedDeviceId)

        override fun emit(targetEntityIdHash: String, targetEntityType: String, revokedDeviceId: String?): String {
            targets += targetEntityIdHash
            return "block-${targets.size}"
        }

        override fun emitWithCascade(
            targetEntityId: DataId,
            targetEntityType: String,
            cascadedEntityIds: List<DataId>,
        ): String? = emit(targetEntityId, targetEntityType)
    }

    private class Fixture(val proxy: TestProxy, val emitter: RecordingEmitter) {
        private val ctx get() = proxy.executionContext

        fun id(path: String) = DataId.StringDataId.create(context = proxy.tContext, type = File.ID, keyValue = path)

        fun row(path: String): Data? = proxy.database.getData(id(path))

        fun isFolder(path: String): Boolean = when (val row = row(path)) {
            null -> false
            is Entity<*> -> row.type.get() == Folder.ID
            else -> row.id == Folder.ID
        }

        suspend fun createFolder(path: String) = ctx.executeAsync<Data>(
            operationId = CreateFolder.ID, caller = null,
            params = mapOf(CreateFolder.Params.PATH to path.toTString(proxy.tContext)),
        )

        suspend fun upload(parentPath: String, fileName: String) = ctx.executeAsync<Data>(
            operationId = UploadFile.ID, caller = null,
            params = mapOf(
                UploadFile.Params.PARENT_PATH to parentPath.toTString(proxy.tContext),
                UploadFile.Params.FILE_NAME to fileName.toTString(proxy.tContext),
                UploadFile.Params.DATA to byteArrayOf(1, 2, 3).toTByteArray(proxy.tContext),
            ),
        )

        suspend fun replace(parentPath: String, fileName: String) = ctx.executeAsync<Data>(
            operationId = ReplaceFile.ID, caller = null,
            params = mapOf(
                ReplaceFile.Params.PARENT_PATH to parentPath.toTString(proxy.tContext),
                ReplaceFile.Params.FILE_NAME to fileName.toTString(proxy.tContext),
                ReplaceFile.Params.DATA to byteArrayOf(9).toTByteArray(proxy.tContext),
            ),
        )

        suspend fun delete(path: String) = ctx.executeAsync<Data>(
            operationId = DeleteFile.ID, caller = null,
            params = mapOf(DeleteFile.Params.PATH to path.toTString(proxy.tContext)),
        )

        suspend fun move(sourcePath: String, targetPath: String) = ctx.executeAsync<Data>(
            operationId = MoveFile.ID, caller = null,
            params = mapOf(
                MoveFile.Params.SOURCE_PATH to sourcePath.toTString(proxy.tContext),
                MoveFile.Params.TARGET_PATH to targetPath.toTString(proxy.tContext),
            ),
        )

        /** A small library: `/Docs`, `/Docs/a.txt` and `/top.txt`. */
        suspend fun seed() {
            createFolder("/Docs")
            upload("/Docs", "a.txt")
            upload("/", "top.txt")
        }

        /** The root is still a folder, the seeded library is still under it, and nothing named the root's id. */
        fun assertRootAndLibraryIntact(what: String) {
            assertTrue(isFolder("/"), "$what: the root row is still a folder")
            assertTrue(isFolder("/Docs"), "$what: /Docs is still there")
            assertNotNull(row("/Docs/a.txt"), "$what: /Docs/a.txt is still there")
            assertNotNull(row("/top.txt"), "$what: /top.txt is still there")
            assertFalse(
                id("/").getDataIdHash().toString() in emitter.targets,
                "$what: no tombstone names the root",
            )
        }
    }

    private fun kotlinx.coroutines.test.TestScope.fixture(): Fixture {
        val emitter = RecordingEmitter()
        return Fixture(createFileProxy(backgroundScope, tombstoneEmitter = emitter), emitter)
    }

    private fun assertRefused(ex: TenshuException, parameter: String, what: String) {
        val error = ex.error
        assertTrue(error is InvalidParameter, "$what: expected InvalidParameter, got $error")
        assertEquals(parameter, error.name.get(), "$what: names the offending parameter")
        assertEquals(InvalidParameter.Reasons.OUT_OF_RANGE, error.reason.get(), what)
    }

    // ---- DeleteFile ----

    @Test
    fun deletingTheRoot_isRefused_andEmitsNoTombstone() = runTest {
        val f = fixture().apply { seed() }

        val ex = assertFailsWith<TenshuException> { f.delete("/") }

        assertRefused(ex, DeleteFile.Params.PATH, "delete /")
        assertTrue(f.emitter.targets.isEmpty(), "a refused delete emits nothing at all")
        f.assertRootAndLibraryIntact("delete /")
    }

    @Test
    fun deletingAPathWithNoNameInIt_isRefused_andEmitsNoTombstone() = runTest {
        val f = fixture().apply { seed() }

        for (path in listOf("", "//", "///")) {
            val ex = assertFailsWith<TenshuException>("delete '$path'") { f.delete(path) }
            assertRefused(ex, DeleteFile.Params.PATH, "delete '$path'")
        }

        assertTrue(f.emitter.targets.isEmpty(), "a refused delete emits nothing at all")
        f.assertRootAndLibraryIntact("delete of an empty or all-slash path")
    }

    @Test
    fun deletingADotSegmentSpellingOfTheRoot_neverReachesTheRootRow() = runTest {
        val f = fixture().apply { seed() }

        // Each is its own key, and a row stored under one must stay removable, so these are not refused.
        for (path in listOf("/.", "/./", "/..", "/Docs/..")) runCatching { f.delete(path) }

        f.assertRootAndLibraryIntact("delete of a dot-segment spelling")
    }

    @Test
    fun deletingAFolderWithATrailingSlash_neverReachesTheRootRow() = runTest {
        val f = fixture().apply { seed() }

        runCatching { f.delete("/Docs/") }

        f.assertRootAndLibraryIntact("delete /Docs/")
    }

    // ---- MoveFile (a rename is a move) ----

    @Test
    fun movingOrRenamingTheRoot_isRefused_andEmitsNoTombstone() = runTest {
        val f = fixture().apply { seed() }

        for (target in listOf("/Renamed", "/Docs/Root")) {
            val ex = assertFailsWith<TenshuException>("move / to $target") { f.move("/", target) }
            assertRefused(ex, MoveFile.Params.SOURCE_PATH, "move / to $target")
            assertNull(f.row(target), "nothing was written at $target")
        }

        assertTrue(f.emitter.targets.isEmpty(), "a refused move emits nothing at all")
        f.assertRootAndLibraryIntact("move /")
    }

    @Test
    fun movingASourceWithNoNameInIt_isRefused() = runTest {
        val f = fixture().apply { seed() }

        for (source in listOf("", "//", "///")) {
            val ex = assertFailsWith<TenshuException>("move '$source'") { f.move(source, "/Renamed") }
            assertRefused(ex, MoveFile.Params.SOURCE_PATH, "move '$source'")
        }

        assertNull(f.row("/Renamed"))
        assertTrue(f.emitter.targets.isEmpty(), "a refused move emits nothing at all")
        f.assertRootAndLibraryIntact("move of an empty or all-slash source")
    }

    @Test
    fun movingADotSegmentSpellingOfTheRoot_neverReachesTheRootRow() = runTest {
        val f = fixture().apply { seed() }

        for (source in listOf("/.", "/./", "/..")) {
            assertFailsWith<TenshuException>("move $source") { f.move(source, "/Renamed") }
        }

        assertNull(f.row("/Renamed"))
        f.assertRootAndLibraryIntact("move of a dot-segment spelling")
    }

    @Test
    fun movingOntoTheRoot_isRefused_andTheRootStaysAFolder() = runTest {
        val f = fixture().apply { seed() }

        assertFailsWith<TenshuException> { f.move("/top.txt", "/") }

        assertTrue(f.emitter.targets.isEmpty(), "a refused move emits nothing at all")
        f.assertRootAndLibraryIntact("move onto /")
    }

    @Test
    fun movingToATargetWithNoNameInIt_isRefused_andWritesNoRow() = runTest {
        val f = fixture().apply { seed() }

        for (target in listOf("", "//")) {
            val ex = assertFailsWith<TenshuException>("move to '$target'") { f.move("/top.txt", target) }
            assertRefused(ex, MoveFile.Params.TARGET_PATH, "move to '$target'")
            assertNull(f.row(target), "no row is written under the key '$target'")
        }

        assertTrue(f.emitter.targets.isEmpty(), "a refused move emits nothing at all")
        f.assertRootAndLibraryIntact("move to an empty or all-slash target")
    }

    // ---- The writers that could put another row at the root's key, or at a nameless one ----

    @Test
    fun replacingAFileWithNoName_isRefused_andTheRootStaysAFolder() = runTest {
        val f = fixture().apply { seed() }

        // `parentPath = "/"` with an empty name addresses `/` itself, and a replace writes over what is there.
        val ex = assertFailsWith<TenshuException> { f.replace("/", "") }

        assertRefused(ex, UploadFile.Params.FILE_NAME, "replace / with an empty name")
        f.assertRootAndLibraryIntact("replace over /")
    }

    @Test
    fun uploadingAFileWithNoName_isRefused_andTheRootStaysAFolder() = runTest {
        val f = fixture().apply { seed() }

        val ex = assertFailsWith<TenshuException> { f.upload("/", "") }

        assertRefused(ex, UploadFile.Params.FILE_NAME, "upload to / with an empty name")
        f.assertRootAndLibraryIntact("upload over /")
    }

    @Test
    fun creatingAFolderWithNoNameInItsPath_isRefused_andWritesNoRow() = runTest {
        val f = fixture().apply { seed() }

        for (path in listOf("", "//")) {
            val ex = assertFailsWith<TenshuException>("create '$path'") { f.createFolder(path) }
            assertRefused(ex, CreateFolder.Params.PATH, "create '$path'")
            assertNull(f.row(path), "no row is written under the key '$path'")
        }

        f.assertRootAndLibraryIntact("create of an empty or all-slash path")
    }

    // ---- What is NOT structural ----

    /**
     * `/Trash` is created on demand by whoever trashes first, and Drive lists it like any other folder:
     * deleting it is an ordinary delete with an ordinary tombstone, and it can be made again.
     */
    @Test
    fun theTrashFolder_isAnOrdinaryFolder_thatCanBeDeletedAndMadeAgain() = runTest {
        val f = fixture().apply { seed() }
        f.createFolder(TRASH_ROOT)

        f.delete(TRASH_ROOT)

        assertNull(f.row(TRASH_ROOT), "the trash folder is deleted like any other")
        assertEquals(listOf(f.id(TRASH_ROOT).getDataIdHash().toString()), f.emitter.targets, "with its own tombstone")
        f.createFolder(TRASH_ROOT)
        assertTrue(f.isFolder(TRASH_ROOT), "and it can be created again")
        f.assertRootAndLibraryIntact("delete /Trash")
    }
}
