package org.tenshu.core.common.proxy

import android.content.ContextWrapper
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.tenshu.core.TByteArray
import org.tenshu.core.common.impl.TByteArrayDto

/**
 * Every logical path, once normalised, stays strictly inside the content root.
 *
 * Each entry point has its own case, against a real file sitting just outside the root, so a reader
 * that skipped the resolver would return its bytes and a writer would change them. A refused path
 * reads as absent and raises on the write side; the last cases pin the path shapes real callers use,
 * which must keep working.
 */
class AndroidFileDatabaseConfinementTest {

    private val sandbox: File = createTempDirectory("android-file-db-confinement").toFile()
    private val filesDir: File = File(sandbox, "files").apply { mkdirs() }
    private val db = AndroidFileDatabaseImpl(
        object : ContextWrapper(null) {
            override fun getFilesDir(): File = this@AndroidFileDatabaseConfinementTest.filesDir
            override fun getDataDir(): File = sandbox
        }
    )

    private val root: File = db.contentRoot()

    /** Stands for anything right beside the content root. */
    private val outside: File = File(sandbox, "outside.bin").apply { writeBytes(OUTSIDE_BYTES) }

    /** Shares the root's name as a prefix, which a bare `startsWith(root)` would let through. */
    private val prefixSibling: File =
        File(sandbox, "content-sibling/outside.bin").apply {
            parentFile?.mkdirs()
            writeBytes(OUTSIDE_BYTES)
        }

    @AfterTest
    fun cleanUp() {
        sandbox.deleteRecursively()
    }

    private fun assertOutsideUntouched(path: String) {
        assertContentEquals(OUTSIDE_BYTES, outside.readBytes(), "the outside file changed via $path")
        assertContentEquals(OUTSIDE_BYTES, prefixSibling.readBytes(), "the sibling changed via $path")
        assertEquals(
            setOf("content", "content-sibling", "files", "outside.bin"),
            sandbox.list().orEmpty().toSet(),
            "something landed beside the root via $path",
        )
    }

    // ---- the write side raises ----------------------------------------------------------------

    @Test
    fun writeRawByteArray_refusesEveryEscape() {
        (ESCAPES + ROOT_ALIASES + NUL_PATH).forEach { path ->
            assertFailsWith<RefusedFilePathException>(path) { db.writeRawByteArray(path, NEW_BYTES) }
            assertOutsideUntouched(path)
        }
    }

    @Test
    fun writeByteArray_refusesEveryEscape() {
        (ESCAPES + ROOT_ALIASES + NUL_PATH).forEach { path ->
            assertFailsWith<RefusedFilePathException>(path) {
                db.writeByteArray(path, TByteArrayDto(NEW_BYTES))
            }
            assertOutsideUntouched(path)
        }
    }

    /** A payload this store does not write must not turn a refused path into a quiet success. */
    @Test
    fun writeByteArray_refusesAnEscapeWhateverThePayloadType() {
        val notADto = object : TByteArray by TByteArrayDto(NEW_BYTES) {}

        assertFailsWith<RefusedFilePathException> { db.writeByteArray("/../new.bin", notADto) }
    }

    @Test
    fun writeBytesRange_refusesEveryEscape() {
        (ESCAPES + ROOT_ALIASES + NUL_PATH).forEach { path ->
            assertFailsWith<RefusedFilePathException>(path) { db.writeBytesRange(path, 0, NEW_BYTES) }
            assertOutsideUntouched(path)
        }
    }

    @Test
    fun aRefusedMoveTarget_raisesAndKeepsTheSourceBytes() {
        (ESCAPES + ROOT_ALIASES + NUL_PATH).forEach { target ->
            db.writeRawByteArray("/source.bin", NEW_BYTES)

            assertFailsWith<RefusedFilePathException>(target) { db.moveFile("/source.bin", target) }

            assertContentEquals(NEW_BYTES, File(root, "source.bin").readBytes(), "source lost via $target")
            assertOutsideUntouched(target)
        }
    }

    /** `/folder/.` is inside the root but names the directory holding the source. */
    @Test
    fun aMoveOntoADirectoryHoldingFiles_raisesAndKeepsThem() {
        db.writeRawByteArray("/folder/a.jpg", NEW_BYTES)
        db.writeRawByteArray("/folder/b.jpg", NEW_BYTES)

        assertFailsWith<RefusedFilePathException> { db.moveFile("/folder/a.jpg", "/folder/.") }

        assertTrue(File(root, "folder/a.jpg").isFile, "the source survives")
        assertTrue(File(root, "folder/b.jpg").isFile, "its neighbour survives")
    }

    /** A folder move leaves its emptied directory behind, and a file may take that name. */
    @Test
    fun aMoveOntoAnEmptyDirectory_stillReplacesIt() {
        File(root, "emptied").mkdirs()
        db.writeRawByteArray("/source.bin", NEW_BYTES)

        db.moveFile("/source.bin", "/emptied")

        assertContentEquals(NEW_BYTES, File(root, "emptied").readBytes())
    }

    // ---- the read side reads as absent ---------------------------------------------------------

    @Test
    fun readBytes_readsAnEscapeAsAbsent() {
        (ESCAPES + ROOT_ALIASES + NUL_PATH).forEach { path -> assertNull(db.readBytes(path), path) }
    }

    @Test
    fun fileSize_readsAnEscapeAsAbsent() {
        (ESCAPES + ROOT_ALIASES + NUL_PATH).forEach { path -> assertNull(db.fileSize(path), path) }
    }

    @Test
    fun readBytesRange_readsAnEscapeAsAbsent() {
        (ESCAPES + ROOT_ALIASES + NUL_PATH).forEach { path ->
            assertNull(db.readBytesRange(path, 0, 4), path)
        }
    }

    @Test
    fun lastModifiedMs_readsAnEscapeAsAbsent() {
        (ESCAPES + ROOT_ALIASES + NUL_PATH).forEach { path -> assertNull(db.lastModifiedMs(path), path) }
    }

    @Test
    fun deleteFile_leavesEverythingOutsideTheRoot() {
        db.writeRawByteArray("/kept.bin", NEW_BYTES)

        (ESCAPES + ROOT_ALIASES + NUL_PATH).forEach { path ->
            db.deleteFile(path)
            assertOutsideUntouched(path)
        }

        assertTrue(File(root, "kept.bin").isFile, "the store's own files survive")
    }

    /** The source side of a move is a read: outside the root there is nothing of ours to move. */
    @Test
    fun aRefusedMoveSource_isTheAbsentNoOp() {
        ESCAPES.forEach { source ->
            db.moveFile(source, "/landed.bin")

            assertFalse(File(root, "landed.bin").exists(), "bytes came in from outside via $source")
            assertOutsideUntouched(source)
        }
    }

    /**
     * ⚠ The order matters: `MoveFileImplementation` calls this after detaching the row, and a
     * metadata-only move has no bytes here. It stays the documented no-op even with a bad target.
     */
    @Test
    fun anAbsentSource_withARefusedTarget_isStillTheNoOp() {
        ESCAPES.forEach { target -> db.moveFile("/never-fetched.bin", target) }
    }

    // ---- getFile takes a host path --------------------------------------------------------------

    @Test
    fun getFile_refusesAHostPathOutsideTheRoot() {
        assertNull(db.getFile(outside.path))
        assertNull(db.getFile(prefixSibling.path))
        assertNull(db.getFile("${root.path}/../outside.bin"))
        assertNull(db.getFile("${root.path}/inside.bin\u0000.ignored"))
        assertNull(db.getFile("outside.bin"), "a relative path names no file in the root")
    }

    @Test
    fun getFile_stillOpensWhatReadBytesHandedOut() {
        db.writeRawByteArray("/.thumbnails/content/list", NEW_BYTES)

        val handedOut = assertNotNull(db.readBytes("/.thumbnails/content/list")).let {
            String((it as org.tenshu.core.common.client.FileByteArray).fileId)
        }

        assertContentEquals(NEW_BYTES, assertNotNull(db.getFile(handedOut)).readBytes())
    }

    // ---- what real callers pass keeps working ---------------------------------------------------

    @Test
    fun theShapesRealCallersUse_roundTripToTheSameFile() {
        LEGITIMATE_PATHS.forEach { path ->
            db.writeRawByteArray(path, NEW_BYTES)

            assertContentEquals(NEW_BYTES, assertNotNull(db.readBytes(path), path).get(), path)
            assertEquals(NEW_BYTES.size.toLong(), db.fileSize(path), path)
            assertContentEquals(NEW_BYTES, db.readBytesRange(path, 0, NEW_BYTES.size), path)
            assertNotNull(db.lastModifiedMs(path), path)
            assertTrue(File(root, path).isFile, "$path must land under the root")

            db.deleteFile(path)
            assertNull(db.fileSize(path), path)
        }
    }

    /** The manifest applier's promote: a `.tenshu-partial` sibling moved onto the real path. */
    @Test
    fun aPartialSibling_promotesOntoTheRealPath() {
        val path = "/.shared/realm-1/file-1"

        db.writeBytesRange("$path.tenshu-partial", 0, NEW_BYTES)
        db.moveFile("$path.tenshu-partial", path)

        assertContentEquals(NEW_BYTES, assertNotNull(db.readBytes(path)).get())
        assertNull(db.fileSize("$path.tenshu-partial"))
    }

    @Test
    fun aDotDotThatStaysInside_namesTheNormalisedFile() {
        db.writeRawByteArray("/folder/../landed.bin", NEW_BYTES)

        assertTrue(File(root, "landed.bin").isFile)
        assertFalse(File(root, "folder").exists(), "normalised before use, so no stray directory")
    }

    // ---- Control's own state, which shares `filesDir` with the root -----------------------------

    /** The reproduced failure: a Drive file at one of these paths overwrote the live database. */
    @Test
    fun aFileNamedLikeTheObjectStoreNeverReachesIt() {
        val store = STORE_FILES.map { File(filesDir, it).apply { writeBytes(OUTSIDE_BYTES) } }

        for (name in STORE_FILES) {
            assertNull(db.fileSize("/$name"), "/$name read Control's file")
            assertNull(db.readBytes("/../files/$name"), "a path out of the root read $name")
            assertNull(db.readBytes("/$name"), "/$name read Control's file")
            db.writeRawByteArray("/$name", NEW_BYTES)
            db.writeBytesRange("/$name", 0, NEW_BYTES)
            db.deleteFile("/$name")
        }

        store.forEach { assertContentEquals(OUTSIDE_BYTES, it.readBytes(), "${it.name} changed") }
    }

    @Test
    fun aMoveCannotTakeOrReplaceControlsFiles() {
        val live = File(filesDir, "objects.db").apply { writeBytes(OUTSIDE_BYTES) }
        db.writeRawByteArray("/mine.bin", NEW_BYTES)

        db.moveFile("/mine.bin", "/objects.db")
        db.moveFile("/objects.db", "/elsewhere.bin")

        assertContentEquals(OUTSIDE_BYTES, live.readBytes())
        assertContentEquals(NEW_BYTES, File(root, "elsewhere.bin").readBytes())
    }

    /** The IPC-facing door: a host path naming the database is refused even though it is in `filesDir`. */
    @Test
    fun getFileRefusesControlsFilesByHostPath() {
        STORE_FILES.forEach { File(filesDir, it).writeBytes(OUTSIDE_BYTES) }
        File(filesDir, ".previews").mkdirs()
        File(filesDir, ".previews/entry").writeBytes(OUTSIDE_BYTES)

        STORE_FILES.forEach { assertNull(db.getFile(File(filesDir, it).path), "$it was opened") }
        assertNull(db.getFile(File(filesDir, ".previews/entry").path))
        assertNull(db.getFile("${root.path}/../files/objects.db"))
    }

    /** State Control adds later is protected with no list to update. */
    @Test
    fun stateAddedBesideTheRootLaterIsOutOfReach() {
        val later = File(filesDir, "state-added-in-a-later-release").apply { writeBytes(OUTSIDE_BYTES) }

        assertNull(db.readBytes("/${later.name}"))
        assertNull(db.getFile(later.path))
    }

    private companion object {
        val OUTSIDE_BYTES = byteArrayOf(7, 7, 7, 7)
        val NEW_BYTES = byteArrayOf(1, 2, 3)

        val ESCAPES = listOf(
            "/../outside.bin",
            "../outside.bin",
            "/a/../../outside.bin",
            "/./../outside.bin",
            "//..//outside.bin",
            "/a/b/../../../outside.bin",
            "/../content-sibling/outside.bin",
        )

        val STORE_FILES = listOf("objects.db", "objects.db-wal", "objects.db-shm", "objects.db.lock")

        /** Inside by the prefix rule's letter, but the root is a directory and never a file. */
        val ROOT_ALIASES = listOf("/", "//", ".", "/.", "/a/..", "/a/b/../..")

        /** A NUL ends the C string the OS receives, so it would open a different file. */
        const val NUL_PATH = "/inside.bin\u0000.tenshu-partial"

        /** Reserved prefixes, sidecars, and names that merely contain dots. */
        val LEGITIMATE_PATHS = listOf(
            "/Photos/2026/img.jpg",
            "relative/model.bin",
            "/.shared/realm-1/file-1",
            "/.thumbnails/content-1/list",
            "/.unsent-content/content-1",
            "/.contacts/photos/.superseded",
            "/.health/streams/workout-1",
            "/inference/arrivals.queue",
            "/regions/region-1.pmtiles.part",
            "/photo.jpg.tenshu-partial",
            "/..hidden",
            "/...",
            "/name..with..dots",
            "/trailing.",
            "/with space/ünïcode ✓.txt",
        )
    }
}
