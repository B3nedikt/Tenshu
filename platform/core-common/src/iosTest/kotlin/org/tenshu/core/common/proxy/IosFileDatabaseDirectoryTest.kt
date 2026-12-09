package org.tenshu.core.common.proxy

import kotlinx.cinterop.BooleanVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A logical path can name a real directory: a file's parent is one on disk. [FileDatabase] stores
 * files, so its operations act on a regular file and leave a directory, and what is in it, alone.
 */
@OptIn(ExperimentalForeignApi::class)
class IosFileDatabaseDirectoryTest {

    private val root: String =
        "${NSTemporaryDirectory()}ios-filedb-directory-test-${Random.nextLong()}"

    private val db = IosFileDatabase(root = root)

    @AfterTest
    fun cleanUp() {
        NSFileManager.defaultManager.removeItemAtPath(root, error = null)
        NSFileManager.defaultManager.removeItemAtPath(outsideRoot, error = null)
    }

    private val outsideRoot: String get() = "$root-outside"

    /** What deleting a folder with subfolders leaves: its directories, with no file in any of them. */
    private fun leaveEmptyTree(path: String) {
        db.writeRawByteArray("$path/sub/deep/child.bin", byteArrayOf(1))
        db.writeRawByteArray("$path/other/child.bin", byteArrayOf(2))
        db.deleteFile("$path/sub/deep/child.bin")
        db.deleteFile("$path/other/child.bin")
        db.deleteFile(path)
        assertTrue(isDirectory("$path/sub/deep"), "fixture")
    }

    private fun isDirectory(logicalPath: String): Boolean = memScoped {
        val directory = alloc<BooleanVar>()
        NSFileManager.defaultManager.fileExistsAtPath("$root$logicalPath", isDirectory = directory.ptr) &&
            directory.value
    }

    // ---- deleteFile ------------------------------------------------------------------------------

    @Test
    fun deletingAFolderPathKeepsEverythingUnderIt() {
        db.writeRawByteArray("/folder/child.bin", byteArrayOf(1, 2))
        db.writeRawByteArray("/folder/sub/grandchild.bin", byteArrayOf(3))

        db.deleteFile("/folder")

        assertContentEquals(byteArrayOf(1, 2), db.readBytes("/folder/child.bin")?.get())
        assertContentEquals(byteArrayOf(3), db.readBytes("/folder/sub/grandchild.bin")?.get())
    }

    @Test
    fun deletingAnEmptyFolderPathLeavesTheDirectory() {
        db.writeRawByteArray("/folder/child.bin", byteArrayOf(1))
        db.deleteFile("/folder/child.bin")

        db.deleteFile("/folder")

        assertTrue(isDirectory("/folder"), "deleteFile removes files, on every platform")
    }

    @Test
    fun deletingAFileRemovesOnlyThatFile() {
        db.writeRawByteArray("/folder/doomed.bin", byteArrayOf(1))
        db.writeRawByteArray("/folder/sibling.bin", byteArrayOf(2))

        db.deleteFile("/folder/doomed.bin")

        assertNull(db.fileSize("/folder/doomed.bin"))
        assertContentEquals(byteArrayOf(2), db.readBytes("/folder/sibling.bin")?.get())
    }

    /** Foundation writes the name and the delete passes it to the OS, in either Unicode form. */
    @Test
    fun deletingAFileWithANonAsciiNameRemovesIt() {
        val composed = "/Fotos/München.jpg"
        val decomposed = "/Fotos/Köln.jpg"
        db.writeRawByteArray(composed, byteArrayOf(1))
        db.writeRawByteArray(decomposed, byteArrayOf(2))

        db.deleteFile(composed)
        db.deleteFile(decomposed)

        assertNull(db.fileSize(composed))
        assertNull(db.fileSize(decomposed))
    }

    /** The OS reads a C string, so a NUL would end the path early and name a different file. */
    @Test
    fun aPathWithANulDeletesNothing() {
        db.writeRawByteArray("/keep.bin", byteArrayOf(7))

        db.deleteFile("/keep.bin\u0000.tmp")

        assertContentEquals(byteArrayOf(7), db.readBytes("/keep.bin")?.get())
    }

    // ---- reads -----------------------------------------------------------------------------------

    /**
     * "Has local bytes" is asked through these. A directory answering with its own entry size would
     * make a file row at that path look downloaded, with nothing there to read.
     */
    @Test
    fun aDirectoryReadsAsAnAbsentFile() {
        db.writeRawByteArray("/folder/child.bin", byteArrayOf(1))
        db.deleteFile("/folder/child.bin")

        assertTrue(isDirectory("/folder"), "fixture")
        assertNull(db.fileSize("/folder"))
        assertNull(db.lastModifiedMs("/folder"))
        assertNull(db.readBytes("/folder"))
        assertNull(db.readBytesRange("/folder", offset = 0, length = 16))
    }

    @Test
    fun anEmptyFileIsStillPresent() {
        db.writeRawByteArray("/empty.bin", ByteArray(0))

        assertTrue(db.fileSize("/empty.bin") == 0L, "an empty file is not an absent one")
        assertTrue(db.lastModifiedMs("/empty.bin") != null)
        assertContentEquals(ByteArray(0), db.readBytesRange("/empty.bin", offset = 0, length = 16))
    }

    // ---- moveFile --------------------------------------------------------------------------------

    @Test
    fun movingAFolderPathMovesNothing() {
        db.writeRawByteArray("/folder/child.bin", byteArrayOf(1, 2))

        db.moveFile("/folder", "/elsewhere")

        assertContentEquals(byteArrayOf(1, 2), db.readBytes("/folder/child.bin")?.get())
        assertNull(db.readBytes("/elsewhere/child.bin"))
        assertFalse(isDirectory("/elsewhere"), "the absent-source no-op creates nothing")
    }

    @Test
    fun movingAFolderPathLeavesAFileAtTheDestination() {
        db.writeRawByteArray("/folder/child.bin", byteArrayOf(1))
        db.writeRawByteArray("/resident.bin", byteArrayOf(9))

        db.moveFile("/folder", "/resident.bin")

        assertContentEquals(byteArrayOf(9), db.readBytes("/resident.bin")?.get())
        assertContentEquals(byteArrayOf(1), db.readBytes("/folder/child.bin")?.get())
    }

    // ---- the empty directory a removed folder leaves behind ---------------------------------------

    /** The folder is gone from the realm and its directory is not: a file may now take the name. */
    @Test
    fun aWriteReplacesAnEmptyDirectoryAtItsPath() {
        db.writeRawByteArray("/name/child.bin", byteArrayOf(1))
        db.deleteFile("/name/child.bin")
        db.deleteFile("/name")

        db.writeRawByteArray("/name", byteArrayOf(4, 5))

        assertContentEquals(byteArrayOf(4, 5), db.readBytes("/name")?.get())
    }

    @Test
    fun aRangedWriteReplacesAnEmptyDirectoryAtItsPath() {
        db.writeRawByteArray("/name/child.bin", byteArrayOf(1))
        db.deleteFile("/name/child.bin")
        db.deleteFile("/name")

        db.writeBytesRange("/name", offset = 0, bytes = byteArrayOf(4, 5))
        db.writeBytesRange("/name", offset = 2, bytes = byteArrayOf(6))

        assertContentEquals(byteArrayOf(4, 5, 6), db.readBytes("/name")?.get())
    }

    @Test
    fun aMoveReplacesAnEmptyDirectoryAtItsDestination() {
        db.writeRawByteArray("/name/child.bin", byteArrayOf(1))
        db.deleteFile("/name/child.bin")
        db.deleteFile("/name")
        db.writeRawByteArray("/source.bin", byteArrayOf(4, 5))

        db.moveFile("/source.bin", "/name")

        assertContentEquals(byteArrayOf(4, 5), db.readBytes("/name")?.get())
        assertNull(db.readBytes("/source.bin"))
    }

    @Test
    fun aWriteOverADirectoryHoldingFilesRaisesAndKeepsThem() {
        db.writeRawByteArray("/name/child.bin", byteArrayOf(1))

        assertFailsWith<IllegalStateException> { db.writeRawByteArray("/name", byteArrayOf(2)) }

        assertContentEquals(byteArrayOf(1), db.readBytes("/name/child.bin")?.get())
    }

    @Test
    fun aRangedWriteOverADirectoryHoldingFilesRaisesAndKeepsThem() {
        db.writeRawByteArray("/name/child.bin", byteArrayOf(1))

        assertFailsWith<IllegalStateException> {
            db.writeBytesRange("/name", offset = 0, bytes = byteArrayOf(2))
        }

        assertContentEquals(byteArrayOf(1), db.readBytes("/name/child.bin")?.get())
    }

    // ---- the empty tree a removed folder with subfolders leaves behind -----------------------------

    @Test
    fun aWriteReplacesAnEmptyDirectoryTreeAtItsPath() {
        leaveEmptyTree("/name")

        db.writeRawByteArray("/name", byteArrayOf(4, 5))

        assertContentEquals(byteArrayOf(4, 5), db.readBytes("/name")?.get())
    }

    @Test
    fun aRangedWriteReplacesAnEmptyDirectoryTreeAtItsPath() {
        leaveEmptyTree("/name")

        db.writeBytesRange("/name", offset = 0, bytes = byteArrayOf(4, 5))

        assertContentEquals(byteArrayOf(4, 5), db.readBytes("/name")?.get())
    }

    @Test
    fun aMoveReplacesAnEmptyDirectoryTreeAtItsDestination() {
        leaveEmptyTree("/name")
        db.writeRawByteArray("/source.bin", byteArrayOf(4, 5))

        db.moveFile("/source.bin", "/name")

        assertContentEquals(byteArrayOf(4, 5), db.readBytes("/name")?.get())
        assertNull(db.readBytes("/source.bin"))
    }

    /** A refused write changes nothing, including the empty directories beside the kept file. */
    @Test
    fun aWriteOverATreeHoldingAFileLeavesTheWholeTree() {
        db.writeRawByteArray("/name/empty/child.bin", byteArrayOf(1))
        db.deleteFile("/name/empty/child.bin")
        db.writeRawByteArray("/name/kept/deep/child.bin", byteArrayOf(2))

        assertFailsWith<IllegalStateException> { db.writeRawByteArray("/name", byteArrayOf(3)) }

        assertContentEquals(byteArrayOf(2), db.readBytes("/name/kept/deep/child.bin")?.get())
        assertTrue(isDirectory("/name/empty"), "a refused write must not prune part of the tree")
    }

    @Test
    fun aMoveOntoATreeHoldingAFileRaisesAndLeavesTheWholeTree() {
        db.writeRawByteArray("/name/empty/child.bin", byteArrayOf(1))
        db.deleteFile("/name/empty/child.bin")
        db.writeRawByteArray("/name/kept/child.bin", byteArrayOf(2))
        db.writeRawByteArray("/source.bin", byteArrayOf(3))

        assertFailsWith<RefusedFilePathException> { db.moveFile("/source.bin", "/name") }

        assertContentEquals(byteArrayOf(2), db.readBytes("/name/kept/child.bin")?.get())
        assertContentEquals(byteArrayOf(3), db.readBytes("/source.bin")?.get())
        assertTrue(isDirectory("/name/empty"))
    }

    /** A link is an entry in the tree, not more of it, so nothing it points at is touched. */
    @Test
    fun clearingATreeNeverFollowsASymbolicLink() {
        val fm = NSFileManager.defaultManager
        fm.createDirectoryAtPath(
            path = "$outsideRoot/sub",
            withIntermediateDirectories = true,
            attributes = null,
            error = null,
        )
        db.writeRawByteArray("/name/child.bin", byteArrayOf(1))
        db.deleteFile("/name/child.bin")
        assertTrue(
            fm.createSymbolicLinkAtPath("$root/name/link", withDestinationPath = outsideRoot, error = null),
            "fixture",
        )

        assertFailsWith<IllegalStateException> { db.writeRawByteArray("/name", byteArrayOf(2)) }

        assertTrue(fm.fileExistsAtPath("$outsideRoot/sub"), "the link's target must be left alone")
    }

    @Test
    fun aWriteWithATrailingSeparatorLeavesAnEmptyDirectoryTree() {
        leaveEmptyTree("/name")

        runCatching { db.writeRawByteArray("/name/", byteArrayOf(2)) }
        runCatching { db.writeBytesRange("/name/", offset = 0, bytes = byteArrayOf(2)) }

        assertTrue(isDirectory("/name/sub/deep"))
    }

    /**
     * The root is a directory like any other to `rmdir`, and an owner's root carries its backup
     * exclusion on the directory entry, so removing it while empty would lose that flag.
     */
    @Test
    fun aWriteNamingTheRootLeavesTheRootDirectory() {
        db.writeRawByteArray("/only.bin", byteArrayOf(1))
        db.deleteFile("/only.bin")

        listOf("/", "//", "/.", "./").forEach { path ->
            runCatching { db.writeRawByteArray(path, byteArrayOf(2)) }
            runCatching { db.writeBytesRange(path, offset = 0, bytes = byteArrayOf(2)) }

            assertTrue(isDirectory(""), "a write to '$path' must not remove the root")
        }
    }

    /** A trailing separator names the directory itself, so a write there is not a file taking it. */
    @Test
    fun aWriteWithATrailingSeparatorLeavesAnEmptyDirectory() {
        db.writeRawByteArray("/name/child.bin", byteArrayOf(1))
        db.deleteFile("/name/child.bin")

        runCatching { db.writeRawByteArray("/name/", byteArrayOf(2)) }
        runCatching { db.writeBytesRange("/name/", offset = 0, bytes = byteArrayOf(2)) }

        assertTrue(isDirectory("/name"))
    }

    /** A write to a NUL path must not clear the directory at the shorter name either. */
    @Test
    fun aWriteToAPathWithANulLeavesAnEmptyDirectoryAtTheShorterName() {
        db.writeRawByteArray("/name/child.bin", byteArrayOf(1))
        db.deleteFile("/name/child.bin")

        runCatching { db.writeRawByteArray("/name\u0000.tmp", byteArrayOf(2)) }

        assertTrue(isDirectory("/name"))
    }
}
