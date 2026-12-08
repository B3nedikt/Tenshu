package app.tenshu.drive.data

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

private const val DIRECTORY_PREFIX = "shared-open-"
private const val LEFTOVER_AGE_MILLIS = 60L * 60 * 1000

actual fun platformSharedFileStore(): SharedFileStore = JvmSharedFileStore

/**
 * On Android `java.io.tmpdir` is the app's private cache dir, which Drive's FileProvider exposes for
 * *Open in another app*. On desktop it can be a shared directory, so the per-file directory is
 * closed to other users before anything is written into it.
 *
 * ⚠ `java.io.File`, not `java.nio.file`: Drive's `minSdk` is 24 and `Files` arrived in API 26.
 */
private object JvmSharedFileStore : SharedFileStore {

    private val swept = AtomicBoolean(false)

    override fun create(fileName: String, realmId: String): SharedFileWriter? = try {
        if (swept.compareAndSet(false, true)) sweepSharedFileLeftovers(LEFTOVER_AGE_MILLIS)
        val root = File(System.getProperty("java.io.tmpdir"))
        val tag = if (realmId.isEmpty()) "" else sharedRealmDirectoryTag(realmId) + "-"
        val directory = File(root, DIRECTORY_PREFIX + tag + UUID.randomUUID())
        check(directory.mkdir())
        directory.setReadable(false, false)
        directory.setWritable(false, false)
        directory.setExecutable(false, false)
        directory.setReadable(true, true)
        directory.setWritable(true, true)
        directory.setExecutable(true, true)
        val file = File(directory, fileName)
        check(file.parentFile == directory)
        JvmSharedFileWriter(file, BufferedOutputStream(FileOutputStream(file)))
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

    override fun deleteRealm(realmId: String, createdBefore: Long) {
        try {
            val prefix = DIRECTORY_PREFIX + sharedRealmDirectoryTag(realmId) + "-"
            File(System.getProperty("java.io.tmpdir"))
                .listFiles { file -> file.name.startsWith(prefix) && file.isDirectory && file.lastModified() < createdBefore }
                ?.forEach(::deleteWithoutFollowingLinks)
        } catch (_: Exception) {
        }
    }

    /**
     * ⚠⚠ The temp directory can be shared with other local users, and `deleteRecursively` follows a link to a
     * directory. A link here is not Drive's: it is never followed, and one inside a directory is only removed.
     */
    private fun deleteWithoutFollowingLinks(file: File) {
        if (!isLink(file) && file.isDirectory) file.listFiles()?.forEach(::deleteWithoutFollowingLinks)
        file.delete()
    }

    /** API 24 has no `Files.isSymbolicLink`: a link is a name whose canonical path is not its own. */
    private fun isLink(file: File): Boolean {
        val parent = file.absoluteFile.parentFile?.canonicalFile ?: return false
        val named = File(parent, file.name)
        return named.canonicalFile != named
    }
}

private class JvmSharedFileWriter(
    file: File,
    private val output: BufferedOutputStream,
) : SharedFileWriter {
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

/**
 * Delete the private directories a killed process could not clean up, since they hold another
 * account's plaintext. The age limit protects a file a second desktop window is showing right now.
 */
fun sweepSharedFileLeftovers(olderThanMillis: Long) {
    try {
        val cutoff = System.currentTimeMillis() - olderThanMillis
        File(System.getProperty("java.io.tmpdir"))
            .listFiles { file -> file.isDirectory && file.name.startsWith(DIRECTORY_PREFIX) }
            ?.filter { it.lastModified() < cutoff }
            ?.forEach { it.deleteRecursively() }
    } catch (_: Exception) {
    }
}
