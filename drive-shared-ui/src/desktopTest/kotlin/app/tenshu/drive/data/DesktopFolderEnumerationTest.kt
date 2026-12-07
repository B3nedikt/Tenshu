package app.tenshu.drive.data

import kotlinx.coroutines.test.runTest
import org.junit.Assume.assumeTrue
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DesktopFolderEnumerationTest {

    private val root = Files.createTempDirectory("folder-upload-test").toFile()

    @AfterTest
    fun cleanup() {
        root.deleteRecursively()
    }

    private fun mount() = java.io.File(root, "Library/CloudStorage/TenshuDrive-TenshuDrive/Photos").apply {
        mkdirs()
        resolve("in-the-realm.jpg").writeText("x")
    }

    /**
     * ⚠ Windows lets only an elevated or Developer Mode account create a symlink. Without that the
     * test is skipped, not failed: what it checks still runs on macOS and in CI.
     */
    private fun symlinkOrSkip(link: Path, target: Path) {
        val made = try {
            Files.createSymbolicLink(link, target)
            true
        } catch (_: FileSystemException) {
            false
        }
        assumeTrue("this account cannot create symbolic links", made)
    }

    @Test
    fun theMountOrAFolderInsideIt_isRefused() = runTest {
        val photos = mount()
        val delegate = DesktopFilesRepositoryPlatformDelegate()

        assertFailsWith<OwnDriveLocationException> { delegate.listFolderEntries(photos.path) }
        assertFailsWith<OwnDriveLocationException> { delegate.listFolderEntries(photos.parent) }
    }

    @Test
    fun aSymlinkToTheMount_isRefused() = runTest {
        val link = root.resolve("Holiday").toPath()
        symlinkOrSkip(link, mount().toPath())

        assertFailsWith<OwnDriveLocationException> {
            DesktopFilesRepositoryPlatformDelegate().listFolderEntries(link.toString())
        }
    }

    @Test
    fun aParentOfTheMount_uploadsItsOwnFiles_butNothingFromTheMount() = runTest {
        val photos = mount()
        java.io.File(root, "keep.jpg").writeText("x")
        val linkedDir = root.resolve("linked-dir").toPath()
        val linkedFile = root.resolve("linked.jpg").toPath()
        symlinkOrSkip(linkedDir, photos.toPath())
        symlinkOrSkip(linkedFile, photos.resolve("in-the-realm.jpg").toPath())

        val paths = DesktopFilesRepositoryPlatformDelegate().listFolderEntries(root.path)
            .entries.map { it.relativePath }

        assertTrue("keep.jpg" in paths)
        assertTrue(paths.none { "TenshuDrive-" in it || "in-the-realm" in it || "linked" in it }, "$paths")
    }

    @Test
    fun listFolderEntries_walksTree_directoriesBeforeContainedFiles() = runTest {
        // root/a.txt, root/sub/, root/sub/b.txt, root/sub/deep/c.txt
        java.io.File(root, "a.txt").writeText("a")
        val sub = java.io.File(root, "sub").apply { mkdirs() }
        java.io.File(sub, "b.txt").writeText("b")
        val deep = java.io.File(sub, "deep").apply { mkdirs() }
        java.io.File(deep, "c.txt").writeText("c")

        val listing = DesktopFilesRepositoryPlatformDelegate().listFolderEntries(root.absolutePath)

        assertEquals(root.name, listing.rootFolderName)

        val byPath = listing.entries.associateBy { it.relativePath }
        assertEquals(false, byPath.getValue("a.txt").isDirectory)
        assertEquals(java.io.File(root, "a.txt").absolutePath, byPath.getValue("a.txt").leafUriString)
        assertTrue(byPath.getValue("sub").isDirectory)
        assertEquals("", byPath.getValue("sub").leafUriString)
        // Relative paths use POSIX separators regardless of host OS.
        assertEquals(false, byPath.getValue("sub/b.txt").isDirectory)
        assertEquals(true, byPath.getValue("sub/deep").isDirectory)
        assertEquals(false, byPath.getValue("sub/deep/c.txt").isDirectory)

        val order = listing.entries.map { it.relativePath }
        assertTrue(
            order.indexOf("sub") < order.indexOf("sub/b.txt"),
            "directory must precede the files it contains: $order",
        )
        assertTrue(
            order.indexOf("sub/deep") < order.indexOf("sub/deep/c.txt"),
            "nested directory must precede its files: $order",
        )
    }

    @Test
    fun listFolderEntries_emptyFolder_yieldsNoEntries() = runTest {
        val listing = DesktopFilesRepositoryPlatformDelegate().listFolderEntries(root.absolutePath)
        assertEquals(root.name, listing.rootFolderName)
        assertTrue(listing.entries.isEmpty())
    }
}
