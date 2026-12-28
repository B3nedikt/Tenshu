package org.tenshu.core.common.storage

import java.io.File
import java.io.IOException
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

/**
 * The directory a desktop app hands the proxy an upload in
 * (`docs/proposals/file-streaming-upload.md` D5): the app copies the file here and sends its
 * name, and the proxy, another process, opens it by that name.
 *
 * Why not the path the user picked: on macOS consent to a file is per binary, so what the app
 * may read the proxy may not. Why not the bytes: they would cross the socket in one frame.
 *
 * ⚠⚠ **Plaintext on disk**, outside both apps' own directories (threat model T-C-16): for the
 * length of one upload, and after a crash until a sweep finds it [MAX_AGE_MILLIS] old. The
 * directory is `0700`, which keeps other users out and no process of this one.
 *
 * ⚠⚠ A name is a random token, never a path, and the entry behind it is opened only if it is
 * a regular file, not followed. Every app the proxy admits can send a name, so a name that
 * walked out of the directory, or a link planted in it, would have the proxy upload any file
 * it can read.
 *
 * ⚠ Kept apart from the Finder integration's staging directory, which also holds downloads:
 * nothing here is anything but an upload some app asked for.
 */
class AppUploadStaging(
    dir: File?,
    /** When an entry arrived, in epoch millis; a seam so a test can age an entry. */
    private val arrivedAt: (Path) -> Long? = ::arrivalMillis,
) {
    private val path: Path? = dir?.toPath()

    @Volatile
    private var lastSweep = 0L

    init {
        sweep(System.currentTimeMillis())
    }

    /**
     * The directory, made if it is not there, or `null` when what is at its path is not a real
     * directory.
     *
     * ⚠⚠ Checked on every use, the path itself and not what it leads to: a link there would
     * make every "file in staging" a file somewhere else. A check before use, not a handle.
     * ⚠ A directory removed and made again is taken up again: two processes share this path,
     * and one that held on to the directory it first saw would refuse every upload until it
     * was restarted.
     */
    private fun root(): Path? {
        val root = path ?: return null
        fun isRealDirectory() = runCatching {
            Files.readAttributes(root, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).isDirectory
        }.getOrDefault(false)
        if (!isRealDirectory()) {
            if (Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return null
            runCatching { Files.createDirectories(root) }
            if (!isRealDirectory()) return null
        }
        if (POSIX) {
            val private = runCatching {
                if (Files.getPosixFilePermissions(root, LinkOption.NOFOLLOW_LINKS) != OWNER_ONLY) {
                    Files.setPosixFilePermissions(root, OWNER_ONLY)
                }
            }.isSuccess
            if (!private) return null
        }
        return root
    }

    private fun entry(name: String): Path? = if (NAME.matches(name)) root()?.resolve(name) else null

    /**
     * Copies [source] in and returns the name it is staged under. The caller [discard]s it
     * when its upload is over, however that ends.
     *
     * ⚠ Blocks for the length of the copy, and for as long as a cloud placeholder takes to
     * arrive: call it where a file read may block.
     */
    fun stage(source: Path, maxBytes: Long = Long.MAX_VALUE): String {
        // ⚠ A package (`.key`, `.pages`) is a directory, and copying one makes an empty directory.
        if (!Files.isRegularFile(source)) throw IOException("'${source.fileName}' is not a file")
        val size = Files.size(source)
        check(size <= maxBytes) { "'${source.fileName}' is $size bytes; uploads are limited to $maxBytes" }
        val name = UUID.randomUUID().toString()
        val entry = entry(name) ?: error("upload staging is not available")
        try {
            // Fails if anything is already there, instead of writing through it.
            Files.copy(source, entry)
            if (POSIX) Files.setPosixFilePermissions(entry, PosixFilePermissions.fromString("rw-------"))
        } catch (e: Throwable) {
            runCatching { Files.deleteIfExists(entry) }
            throw e
        }
        return name
    }

    /** The staged upload [name], opened for reading, or `null` when nothing is staged under it. */
    fun open(name: String): SeekableByteChannel? {
        val entry = entry(name) ?: return null
        // ⚠ Swept on use: the proxy stays up for days, and a copy an app staged and then
        // crashed before naming is known to nobody but this sweep. Never the entry asked for.
        val now = System.currentTimeMillis()
        if (now - lastSweep > SWEEP_INTERVAL_MILLIS) sweep(now, except = name)
        val attributes = runCatching {
            Files.readAttributes(entry, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }.getOrNull()
        if (attributes?.isRegularFile != true) return null
        return runCatching {
            Files.newByteChannel(entry, setOf(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))
        }.getOrNull()
    }

    /** Removes what is staged as [name]: the entry itself, never what a link points at. */
    fun discard(name: String) {
        entry(name)?.let { runCatching { Files.deleteIfExists(it) } }
    }

    /**
     * Removes entries that arrived more than [MAX_AGE_MILLIS] before [now]: what a crash left.
     *
     * ⚠ Aged by when the entry appeared, not by its modification time: a staged file is a copy
     * of the user's and may carry that file's dates, and a year-old document must not be swept
     * the moment it lands.
     */
    fun sweep(now: Long, except: String? = null) {
        lastSweep = now
        val root = root() ?: return
        val entries = runCatching { Files.newDirectoryStream(root).use { it.toList() } }.getOrNull() ?: return
        for (entry in entries) {
            if (entry.fileName.toString() == except) continue
            val arrived = arrivedAt(entry) ?: continue
            if (now - arrived > MAX_AGE_MILLIS) runCatching { Files.deleteIfExists(entry) }
        }
    }

    companion object {
        val NAME = Regex("[A-Za-z0-9-]{8,64}")

        const val MAX_AGE_MILLIS = 24 * 60 * 60 * 1000L

        /** How often [open] re-runs the sweep while the process stays up. */
        const val SWEEP_INTERVAL_MILLIS = 60 * 60 * 1000L

        private val OWNER_ONLY = PosixFilePermissions.fromString("rwx------")

        private val POSIX = java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix")

        /** The one both the apps and the proxy of this machine's user use. */
        fun shared(): AppUploadStaging = AppUploadStaging(DesktopAppPaths.sharedFile("upload-staging"))

        /** The inode change time where there is one, else the creation time. `null` if unreadable. */
        private fun arrivalMillis(path: Path): Long? = runCatching {
            if (POSIX) {
                (Files.getAttribute(path, "unix:ctime", LinkOption.NOFOLLOW_LINKS) as FileTime).toMillis()
            } else {
                Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).creationTime().toMillis()
            }
        }.getOrNull()
    }
}
