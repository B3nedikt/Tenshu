package org.tenshu.core.common.proxy

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Every logical path, once normalised, stays strictly inside the content root.
 *
 * Each entry point has its own case, against a real file sitting just outside the root, so a reader
 * that skipped the resolver would return its bytes and a writer would change them. A refused path
 * reads as absent and raises on the write side; the last cases pin the path shapes real callers use,
 * which must keep working.
 *
 * ⚠⚠ The root itself gets cases of its own here: `removeItemAtPath` is recursive, so a path that
 * normalises to the root would delete the entire store.
 */
@OptIn(ExperimentalForeignApi::class)
class IosFileDatabaseConfinementTest {

    private val sandbox: String = "${NSTemporaryDirectory()}ios-filedb-confinement-${Random.nextLong()}"
    private val root: String = "$sandbox/files"
    private val outside: String = "$sandbox/outside.bin"

    /** Shares the root's name as a prefix, which a bare `startsWith(root)` would let through. */
    private val prefixSibling: String = "$sandbox/files-sibling/outside.bin"

    private val db = IosFileDatabase(root = root)

    /** A second store over the sandbox, so the fixture files are placed without the code under test. */
    private val fixture = IosFileDatabase(root = sandbox)

    @BeforeTest
    fun plantOutsideFiles() {
        fixture.writeRawByteArray("outside.bin", OUTSIDE_BYTES)
        fixture.writeRawByteArray("files-sibling/outside.bin", OUTSIDE_BYTES)
        fixture.writeRawByteArray("files/.keep", OUTSIDE_BYTES)
    }

    @AfterTest
    fun cleanUp() {
        NSFileManager.defaultManager.removeItemAtPath(sandbox, error = null)
    }

    private fun exists(path: String) = NSFileManager.defaultManager.fileExistsAtPath(path)

    private fun assertOutsideUntouched(path: String) {
        assertContentEquals(OUTSIDE_BYTES, fixture.readBytes("outside.bin")?.get(), "outside changed via $path")
        assertContentEquals(
            OUTSIDE_BYTES,
            fixture.readBytes("files-sibling/outside.bin")?.get(),
            "the sibling changed via $path",
        )
        assertEquals(
            setOf("files", "files-sibling", "outside.bin"),
            NSFileManager.defaultManager.contentsOfDirectoryAtPath(sandbox, error = null)
                .orEmpty().map { it as String }.toSet(),
            "something landed beside the root via $path",
        )
        assertTrue(exists("$root/.keep"), "the store's own content was removed via $path")
    }

    // ---- the write side raises ----------------------------------------------------------------

    @Test
    fun writeRawByteArrayRefusesEveryEscape() {
        (ESCAPES + ROOT_ALIASES + NUL_PATH).forEach { path ->
            assertFailsWith<RefusedFilePathException>(path) { db.writeRawByteArray(path, NEW_BYTES) }
            assertOutsideUntouched(path)
        }
    }

    @Test
    fun writeByteArrayRefusesEveryEscape() {
        (ESCAPES + ROOT_ALIASES + NUL_PATH).forEach { path ->
            assertFailsWith<RefusedFilePathException>(path) {
                db.writeByteArray(path, org.tenshu.core.common.impl.TByteArrayDto(NEW_BYTES))
            }
            assertOutsideUntouched(path)
        }
    }

    @Test
    fun writeBytesRangeRefusesEveryEscape() {
        (ESCAPES + ROOT_ALIASES + NUL_PATH).forEach { path ->
            assertFailsWith<RefusedFilePathException>(path) { db.writeBytesRange(path, 0, NEW_BYTES) }
            assertOutsideUntouched(path)
        }
    }

    /** ⚠⚠ Includes the root: the move removes its destination first, which would be the store. */
    @Test
    fun aRefusedMoveTargetRaisesAndKeepsTheSourceBytes() {
        (ESCAPES + ROOT_ALIASES + NUL_PATH).forEach { target ->
            db.writeRawByteArray("/source.bin", NEW_BYTES)

            assertFailsWith<RefusedFilePathException>(target) { db.moveFile("/source.bin", target) }

            assertContentEquals(NEW_BYTES, db.readBytes("/source.bin")?.get(), "source lost via $target")
            assertOutsideUntouched(target)
        }
    }

    /** ⚠⚠ `/folder/.` is inside the root but names the directory holding the source. */
    @Test
    fun aMoveOntoADirectoryHoldingFilesRaisesAndKeepsThem() {
        db.writeRawByteArray("/folder/a.jpg", NEW_BYTES)
        db.writeRawByteArray("/folder/b.jpg", NEW_BYTES)

        assertFailsWith<RefusedFilePathException> { db.moveFile("/folder/a.jpg", "/folder/.") }

        assertTrue(exists("$root/folder/a.jpg"), "the source survives")
        assertTrue(exists("$root/folder/b.jpg"), "its neighbour survives")
    }

    /** A folder move leaves its emptied directory behind, and a file may take that name. */
    @Test
    fun aMoveOntoAnEmptyDirectoryStillReplacesIt() {
        NSFileManager.defaultManager.createDirectoryAtPath(
            "$root/emptied",
            withIntermediateDirectories = true,
            attributes = null,
            error = null,
        )
        db.writeRawByteArray("/source.bin", NEW_BYTES)

        db.moveFile("/source.bin", "/emptied")

        assertContentEquals(NEW_BYTES, db.readBytes("/emptied")?.get())
    }

    // ---- the read side reads as absent ---------------------------------------------------------

    @Test
    fun readBytesReadsAnEscapeAsAbsent() {
        (ESCAPES + ROOT_ALIASES + NUL_PATH).forEach { path -> assertNull(db.readBytes(path), path) }
    }

    @Test
    fun fileSizeReadsAnEscapeAsAbsent() {
        (ESCAPES + ROOT_ALIASES + NUL_PATH).forEach { path -> assertNull(db.fileSize(path), path) }
    }

    @Test
    fun readBytesRangeReadsAnEscapeAsAbsent() {
        (ESCAPES + ROOT_ALIASES + NUL_PATH).forEach { path ->
            assertNull(db.readBytesRange(path, 0, 4), path)
        }
    }

    @Test
    fun lastModifiedMsReadsAnEscapeAsAbsent() {
        (ESCAPES + ROOT_ALIASES + NUL_PATH).forEach { path -> assertNull(db.lastModifiedMs(path), path) }
    }

    /** ⚠⚠ Includes the root: this is the case that would otherwise empty the whole store. */
    @Test
    fun deleteFileLeavesTheRootAndEverythingOutsideIt() {
        (ESCAPES + ROOT_ALIASES + NUL_PATH).forEach { path ->
            db.deleteFile(path)
            assertOutsideUntouched(path)
        }
    }

    /** The source side of a move is a read: outside the root there is nothing of ours to move. */
    @Test
    fun aRefusedMoveSourceIsTheAbsentNoOp() {
        (ESCAPES + ROOT_ALIASES).forEach { source ->
            db.moveFile(source, "/landed.bin")

            assertFalse(exists("$root/landed.bin"), "bytes came in from outside via $source")
            assertOutsideUntouched(source)
        }
    }

    /**
     * ⚠ The order matters: `MoveFileImplementation` calls this after detaching the row, and a
     * metadata-only move has no bytes here. It stays the documented no-op even with a bad target.
     */
    @Test
    fun anAbsentSourceWithARefusedTargetIsStillTheNoOp() {
        ESCAPES.forEach { target -> db.moveFile("/never-fetched.bin", target) }
    }

    // ---- what real callers pass keeps working ---------------------------------------------------

    @Test
    fun theShapesRealCallersUseRoundTripToTheSameFile() {
        LEGITIMATE_PATHS.forEach { path ->
            db.writeRawByteArray(path, NEW_BYTES)

            assertContentEquals(NEW_BYTES, assertNotNull(db.readBytes(path), path).get(), path)
            assertEquals(NEW_BYTES.size.toLong(), db.fileSize(path), path)
            assertContentEquals(NEW_BYTES, db.readBytesRange(path, 0, NEW_BYTES.size), path)
            assertNotNull(db.lastModifiedMs(path), path)
            assertTrue(exists("$root/${path.trimStart('/')}"), "$path must land under the root")

            db.deleteFile(path)
            assertNull(db.fileSize(path), path)
        }
    }

    /** The manifest applier's promote: a `.tenshu-partial` sibling moved onto the real path. */
    @Test
    fun aPartialSiblingPromotesOntoTheRealPath() {
        val path = "/.shared/realm-1/file-1"

        db.writeBytesRange("$path.tenshu-partial", 0, NEW_BYTES)
        db.moveFile("$path.tenshu-partial", path)

        assertContentEquals(NEW_BYTES, db.readBytes(path)?.get())
        assertNull(db.fileSize("$path.tenshu-partial"))
    }

    @Test
    fun aDotDotThatStaysInsideNamesTheNormalisedFile() {
        db.writeRawByteArray("/folder/../landed.bin", NEW_BYTES)

        assertTrue(exists("$root/landed.bin"))
        assertFalse(exists("$root/folder"), "normalised before use, so no stray directory")
    }

    /** More `..` than the root has parents must not clamp at `/` and walk back in. */
    @Test
    fun aPathClimbingAboveTheFilesystemRootIsRefused() {
        val climb = "/" + "../".repeat(root.count { it == '/' } + 4) + root.trimStart('/') + "/climbed.bin"

        assertFailsWith<RefusedFilePathException> { db.writeRawByteArray(climb, NEW_BYTES) }
        assertFalse(exists("$root/climbed.bin"))
    }

    /** Roots arrive with a trailing separator from some platform directory APIs. */
    @Test
    fun aRootWithATrailingSeparatorConfinesTheSame() {
        val trailing = IosFileDatabase(root = "$root/")

        trailing.writeRawByteArray("/inside.bin", NEW_BYTES)

        assertContentEquals(NEW_BYTES, db.readBytes("/inside.bin")?.get())
        assertNull(trailing.readBytes("/../outside.bin"))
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
            "/../files-sibling/outside.bin",
        )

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
