package app.tenshu.photos.ui

import app.tenshu.photos.ui.screens.viewer.DesktopViewerVideoFiles
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The private file a video waits in while the macOS player plays it (threat model A5). */
class DesktopViewerVideoFilesTest {

    @Test
    fun `a video is written to a directory of its own and both go when it is deleted`() {
        val file = assertNotNull(DesktopViewerVideoFiles.create("IMG_0001.MOV"))
        assertTrue(file.write(byteArrayOf(1, 2, 3)))
        assertTrue(file.write(byteArrayOf(4)))
        assertTrue(file.close())

        val written = File(file.path)
        assertContentEquals(byteArrayOf(1, 2, 3, 4), written.readBytes())
        assertEquals("video.MOV", written.name, "the player picks its demuxer by the extension")
        val directory = written.parentFile
        assertTrue(directory.name.startsWith("photos-video-"))

        DesktopViewerVideoFiles.delete(file.path)

        assertFalse(written.exists())
        assertFalse(directory.exists())
    }

    @Test
    fun `a name from the library never chooses where the file goes`() {
        val file = assertNotNull(DesktopViewerVideoFiles.create("../../escape/clip.mp4/..x"))
        file.close()

        val written = File(file.path)
        assertEquals("video.x", written.name)
        assertTrue(written.parentFile.name.startsWith("photos-video-"))
        DesktopViewerVideoFiles.delete(file.path)
    }

    @Test
    fun `leftovers older than the limit are swept and a fresh one is kept`() {
        val old = assertNotNull(DesktopViewerVideoFiles.create("old.mp4")).also { it.close() }
        val fresh = assertNotNull(DesktopViewerVideoFiles.create("fresh.mp4")).also { it.close() }
        File(old.path).parentFile.setLastModified(System.currentTimeMillis() - 2 * 60 * 60 * 1000)

        DesktopViewerVideoFiles.sweepLeftovers(olderThanMillis = 60 * 60 * 1000)

        assertFalse(File(old.path).parentFile.exists())
        assertTrue(File(fresh.path).exists())
        DesktopViewerVideoFiles.delete(fresh.path)
    }
}
