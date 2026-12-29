package app.tenshu.photos.ui.screens.viewer

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

private const val DIRECTORY_PREFIX = "photos-video-"
private const val LEFTOVER_AGE_MILLIS = 60L * 60 * 1000

actual fun platformViewerVideoFiles(): ViewerVideoFiles? = DesktopViewerVideoFiles.also { it.sweepOnce() }

/**
 * Windows' player (Media Foundation's media engine) takes a local file, so the video's decrypted bytes
 * wait in one while it plays (threat model A5). ⚠ Not used on macOS, where the player reads the open
 * stream and the viewer asks for no file (`isStreamingPreviewSupported`). ⚠ `java.io.tmpdir`
 * can be shared with other local users: each file gets a directory of its own, closed to everyone else
 * before anything is written into it. On Windows there are no POSIX permissions: the directory takes the
 * ACL of the user's own `%TEMP%`, and the file is deleted while the engine still has it open (it opens
 * it share-delete, `MfVideoPlayerTest`), so the stop's delete never waits for the player.
 */
internal object DesktopViewerVideoFiles : ViewerVideoFiles {

    private val swept = AtomicBoolean(false)

    /**
     * Sweep once per process, off the caller's thread. ⚠ Asked when a viewer is built and not only
     * when a file is made: a Mac streams and makes none, and would otherwise never delete what a
     * build that still wrote files left behind when it was killed.
     */
    fun sweepOnce() {
        if (swept.compareAndSet(false, true)) {
            thread(isDaemon = true, name = "photos-video-sweep") { sweepLeftovers(LEFTOVER_AGE_MILLIS) }
        }
    }

    override fun create(fileName: String): ViewerVideoFile? = try {
        val directory = privateDirectory()
        // ⚠ Only the extension is the file's own: the player picks its demuxer by it, and a name
        // taken whole from the library could carry a path separator.
        val extension = fileName.substringAfterLast('.', "").filter(Char::isLetterOrDigit).take(8)
        val file = File(directory, if (extension.isEmpty()) "video" else "video.$extension")
        DesktopViewerVideoFile(file, BufferedOutputStream(FileOutputStream(file)))
    } catch (_: Exception) {
        null
    }

    override fun delete(path: String) {
        try {
            val file = File(path)
            file.delete()
            file.parentFile?.takeIf { it.name.startsWith(DIRECTORY_PREFIX) }?.delete()
        } catch (_: Exception) {
        }
    }

    /**
     * Delete what a killed process could not: these directories hold plaintext. ⚠ The age limit
     * protects a video a second Photos window is playing right now.
     */
    internal fun sweepLeftovers(olderThanMillis: Long) {
        try {
            val cutoff = System.currentTimeMillis() - olderThanMillis
            root().listFiles { file -> file.name.startsWith(DIRECTORY_PREFIX) }
                // ⚠ A link is never a directory of ours, whatever it points at.
                ?.filter { Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
                ?.filter { it.lastModified() < cutoff }
                ?.forEach { directory ->
                    // ⚠ Never recursive: a link planted here by another user is removed, not followed.
                    directory.listFiles()?.forEach(File::delete)
                    directory.delete()
                }
        } catch (_: Exception) {
        }
    }

    /** Created owner-only in one step where the file system has POSIX permissions, so it is never open. */
    private fun privateDirectory(): File = try {
        val ownerOnly = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
        Files.createTempDirectory(root().toPath(), DIRECTORY_PREFIX, ownerOnly).toFile()
    } catch (_: UnsupportedOperationException) {
        Files.createTempDirectory(root().toPath(), DIRECTORY_PREFIX).toFile()
    }

    private fun root() = File(System.getProperty("java.io.tmpdir"))
}

private class DesktopViewerVideoFile(file: File, private val output: BufferedOutputStream) : ViewerVideoFile {
    override val path: String = file.absolutePath
    private var closed = false

    override fun write(bytes: ByteArray): Boolean = try {
        output.write(bytes)
        true
    } catch (_: IOException) {
        false
    }

    override fun close(): Boolean {
        if (closed) return true
        closed = true
        return try {
            output.close()
            true
        } catch (_: IOException) {
            false
        }
    }
}
