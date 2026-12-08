package app.tenshu.control.bridge

import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.Surface
import org.junit.Assume.assumeFalse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.isRegularFile
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The freedesktop thumbnail entries Control writes for the Linux mount (`desktop-linux-file-manager.md` §5.3). */
class LinuxThumbnailsTest {

    private val root: Path = Files.createTempDirectory("thumbnails")
    private val thumbnails = LinuxThumbnails(root)
    private val file = Path.of("/home/someone/Tenshu Drive/Photos/beach day.jpg")

    @BeforeTest
    fun needsPosixPaths() {
        assumeFalse(
            "POSIX paths and permissions: Windows refuses `?` and `*` in a path and has no rw-------",
            System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true),
        )
    }

    @AfterTest
    fun cleanUp() {
        Files.walk(root).use { it.sorted(Comparator.reverseOrder()).toList() }.forEach { Files.deleteIfExists(it) }
    }

    private fun png(width: Int, height: Int): ByteArray = Surface.makeRasterN32Premul(width, height).use { surface ->
        surface.canvas.clear(0xFF3366CC.toInt())
        surface.makeImageSnapshot().use { it.encodeToData(EncodedImageFormat.PNG)!!.bytes }
    }

    private fun entries(): List<Path> = Files.walk(root).use { s -> s.filter { it.isRegularFile() }.toList() }

    @Test
    fun theUriIsSpelledAsGLibSpellsIt() {
        // GLib 2.80's g_filename_to_uri of the same path, measured on the Ubuntu VM.
        assertEquals(
            "file:///home/x/Tenshu%20Drive/a%20b/%C3%A4%23%25%3F&=+@!$,%3B()%5B%5D~*'.png",
            LinuxThumbnails.uriOf(Path.of("/home/x/Tenshu Drive/a b/ä#%?&=+@!$,;()[]~*'.png")),
        )
    }

    @Test
    fun everySizeIsWrittenWithTheTextThatMakesItValid() {
        assertTrue(thumbnails.write(file, 1_700_000_000, 12345, png(300, 200)))
        val written = entries()
        assertEquals(LinuxThumbnails.SIZES.map { it.first }.toSet(), written.map { root.relativize(it.parent).toString() }.toSet())
        for (entry in written) {
            val text = LinuxThumbnails.textOf(entry)
            assertEquals(LinuxThumbnails.uriOf(file), text["Thumb::URI"])
            assertEquals("1700000000", text["Thumb::MTime"])
            assertEquals("12345", text["Thumb::Size"])
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(entry)))
            val image = Image.makeFromEncoded(Files.readAllBytes(entry))
            val max = LinuxThumbnails.SIZES.first { it.first == root.relativize(entry.parent).toString() }.second
            assertTrue(maxOf(image.width, image.height) <= max, "$entry is ${image.width}x${image.height}")
            image.close()
        }
        assertTrue(thumbnails.isCurrent(file, 1_700_000_000, 12345))
    }

    @Test
    fun anEntryForAnotherVersionOfTheFileIsNotCurrent() {
        thumbnails.write(file, 1_700_000_000, 12345, png(64, 64))
        assertFalse(thumbnails.isCurrent(file, 1_700_000_001, 12345))
        assertFalse(thumbnails.isCurrent(file, 1_700_000_000, 12346))
        assertFalse(thumbnails.isCurrent(file.resolveSibling("other.jpg"), 1_700_000_000, 12345))
    }

    @Test
    fun aFailedEntryCountsAsCurrentAndHoldsNoPicture() {
        thumbnails.writeFailed(file, 5, 6)
        assertTrue(thumbnails.isCurrent(file, 5, 6))
        val entry = entries().single()
        assertEquals(LinuxThumbnails.FAILED_DIR, root.relativize(entry.parent).toString())
        Image.makeFromEncoded(Files.readAllBytes(entry)).use { assertEquals(1, it.width) }
    }

    @Test
    fun aFailedEntryGnomeWroteIsNotOurs() {
        // A refused thumbnailer makes GNOME's factory write this: it must not stop the real thumbnail being written.
        thumbnails.writeFailed(file, 5, 6)
        val ours = entries().single()
        val text = LinuxThumbnails.textOf(ours).filterKeys { it.startsWith("Thumb::") }
        val plain = Surface.makeRasterN32Premul(1, 1).use { s -> s.makeImageSnapshot().use { it.encodeToData(EncodedImageFormat.PNG)!!.bytes } }
        Files.write(ours, LinuxThumbnails.withText(plain, text))
        assertFalse(thumbnails.isCurrent(file, 5, 6))
        thumbnails.write(file, 5, 6, png(32, 32))
        assertFalse(Files.exists(ours), "the real thumbnail replaces the failure")
    }

    @Test
    fun aStillThatDoesNotDecodeWritesNothing() {
        assertFalse(thumbnails.write(file, 1, 1, "not an image".encodeToByteArray()))
        assertTrue(entries().isEmpty())
    }

    @Test
    fun removingAFolderTakesOnlyEntriesUnderIt() {
        val mount = Path.of("/home/someone/Tenshu Drive")
        thumbnails.write(file, 1, 1, png(32, 32))
        thumbnails.writeFailed(mount.resolve("b.png"), 1, 1)
        val elsewhere = Path.of("/home/someone/Tenshu Drive Backup/c.png")
        thumbnails.write(elsewhere, 1, 1, png(32, 32))
        assertEquals(LinuxThumbnails.SIZES.size + 1, thumbnails.removeUnder(mount))
        assertTrue(thumbnails.isCurrent(elsewhere, 1, 1), "a folder whose name only starts the same is left alone")
        assertFalse(thumbnails.isCurrent(file, 1, 1))
    }

    @Test
    fun thumbnailersAreKnownByTheirProgramNames() {
        for (p in listOf("gdk-pixbuf-thumbnailer", "totem-video-thumbnailer", "evince-thumbnailer", "ffmpegthumbnailer")) {
            assertTrue(LinuxDriveMount.isThumbnailer(p), p)
        }
        for (p in listOf("nautilus", "cat", "thunderbird", "gnome-text-editor")) assertFalse(LinuxDriveMount.isThumbnailer(p), p)
    }

    @Test
    fun noStillIsAskedAgainAfterAWhile() {
        thumbnails.writeFailed(file, 5, 6)
        val entry = entries().single()
        val written = Files.getLastModifiedTime(entry).toMillis()
        assertTrue(thumbnails.isCurrent(file, 5, 6, nowMillis = written + 1000))
        assertFalse(thumbnails.isCurrent(file, 5, 6, nowMillis = written + LinuxThumbnails.NO_STILL_RETRY_MILLIS + 1))
    }

    @Test
    fun aPruneKeepsWhatIsWantedAndTakesTemporariesAndSurvivesJunk() {
        val mount = Path.of("/home/someone/Tenshu Drive")
        val kept = mount.resolve("kept.jpg")
        thumbnails.write(file, 1, 1, png(16, 16))
        thumbnails.write(kept, 1, 1, png(16, 16))
        val normal = root.resolve("normal")
        Files.write(normal.resolve(".abc.png.tenshu-123"), byteArrayOf(1, 2, 3))
        Files.write(normal.resolve("junk.png"), "not a png at all".encodeToByteArray())
        Files.createSymbolicLink(normal.resolve("link.png"), normal.resolve("junk.png"))
        val removed = thumbnails.removeUnder(mount) { it == LinuxThumbnails.uriOf(kept) }
        assertEquals(LinuxThumbnails.SIZES.size + 1, removed, "the file's entries and the temporary")
        assertTrue(thumbnails.isCurrent(kept, 1, 1))
        assertFalse(thumbnails.isCurrent(file, 1, 1))
        assertTrue(Files.exists(normal.resolve("junk.png")), "what is not ours is left alone")
    }

    @Test
    fun removingAFileTakesEveryEntryOfIt() {
        thumbnails.write(file, 1, 1, png(32, 32))
        thumbnails.writeFailed(file, 1, 1)
        thumbnails.remove(file)
        assertTrue(entries().isEmpty())
    }
}
