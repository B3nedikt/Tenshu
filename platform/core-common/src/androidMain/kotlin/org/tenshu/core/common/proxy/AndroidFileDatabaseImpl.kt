package org.tenshu.core.common.proxy

import android.content.Context
import android.util.Log
import org.tenshu.core.TByteArray
import org.tenshu.core.common.client.FileByteArrayDto
import org.tenshu.core.common.impl.TByteArrayDto
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile


class AndroidFileDatabaseImpl(private val context: Context) : AndroidFileDatabase {

    companion object {
        private const val TAG = "FileDatabaseImpl"
        internal const val INCOMING_SUFFIX = ".incoming"
    }

    private val contentDirectory = AndroidContentRoot.of(context)

    override fun contentRootLocation(): File = contentDirectory.location()

    /** The root with the move finished. @throws IOException if it cannot finish yet. */
    internal fun contentRoot(): File = contentDirectory.ready()

    /**
     * Maps a logical path onto a file strictly inside the content root, or `null` when it names
     * none: blank, carrying a NUL, outside the root once normalised, or the root itself (which is
     * a directory, never a file). The single resolver behind every entry point here, and the
     * returned path is the normalised one, so what was checked is what gets opened.
     *
     * A refused path follows the side of the contract it is on. A reader answers as for an absent
     * file and [deleteFile] has nothing to do, so one bad row cannot abort a sweep over many. A
     * writer, and the destination of [moveFile], raises through [resolveForWrite], because its
     * caller goes on to believe the bytes landed.
     */
    private fun resolve(filePath: String): File? {
        if (filePath.isBlank() || '\u0000' in filePath) return null
        val root = contentRoot().normalize()
        return File(root, filePath).normalize().takeIf { it.isStrictlyInside(root) }
    }

    private fun resolveForWrite(filePath: String): File {
        require(filePath.isNotBlank()) { "File path cannot be blank." }
        return resolve(filePath) ?: throw RefusedFilePathException(filePath)
    }

    private fun File.isStrictlyInside(root: File): Boolean =
        path.startsWith(root.path + File.separator)

    override fun writeRawByteArray(filePath: String, bytes: ByteArray) {
        val file = resolveForWrite(filePath)

        try {
            // Check if the target path already exists and is a directory
            if (file.exists() && file.isDirectory) {
                val errorMessage =
                    "Cannot write file. Path '$filePath' already exists and is a directory."
                Log.e(TAG, errorMessage)
                throw IOException(errorMessage)
            }

            // Create parent directories if they don't exist
            val parentDir = file.parentFile
            if (parentDir != null && !parentDir.exists()) {
                if (!parentDir.mkdirs()) {
                    val errorMsg = "Failed to create parent directory: ${parentDir.absolutePath}"
                    Log.e(TAG, errorMsg)
                    // Check if the reason mkdirs failed is because a *file* exists
                    // where a directory component was supposed to be.
                    if (parentDir.isFile) {
                        throw IOException("Cannot create parent directory. A file exists at: ${parentDir.absolutePath}")
                    }
                    throw IOException(errorMsg)
                }
                Log.d(TAG, "Created parent directory: ${parentDir.absolutePath}")
            } else if (parentDir != null && parentDir.isFile) {
                // This checks if a parent path component is already a file
                val errorMessage =
                    "Cannot create parent directory for '$filePath'. Path '${parentDir.absolutePath}' exists and is a file, not a directory."
                Log.e(TAG, errorMessage)
                throw IOException(errorMessage)
            }

            // Write the bytes to the file. Overwrites if it's already a file.
            file.outputStream().use { outputStream ->
                outputStream.write(bytes)
            }
            Log.d(TAG, "Successfully wrote ${bytes.size} bytes to ${file.absolutePath}")

        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException writing to ${file.absolutePath}", e)
            throw IOException("Security error writing to storage at $filePath", e)
        } catch (e: IOException) {
            // Log the original exception if it's not one we've already logged and re-thrown by specific checks
            if (!e.message.orEmpty().contains("already exists and is a directory") &&
                !e.message.orEmpty().contains("Failed to create parent directory") &&
                !e.message.orEmpty()
                    .contains("Path '${file.parentFile?.absolutePath}' exists and is a file")
            ) {
                Log.e(TAG, "IOException writing to ${file.absolutePath}", e)
            }
            throw e
        }
    }

    override fun writeByteArray(filePath: String, bytes: TByteArray) {
        // Checked here as well: a payload of another type writes nothing below, and a refused path
        // must still say so.
        resolveForWrite(filePath)

        if (bytes is TByteArrayDto) {
            writeRawByteArray(filePath, bytes.get())
        }
    }

    override fun readBytes(filePath: String): TByteArray? {
        if (filePath.isBlank()) {
            throw IllegalArgumentException("File path cannot be blank.")
        }

        val file = resolve(filePath)?.let { getFile(it.path) } ?: return null
        return FileByteArrayDto(file)
    }

    override fun fileSize(filePath: String): Long? {
        val file = resolve(filePath) ?: return null
        return if (file.exists() && file.isFile) file.length() else null
    }

    /**
     * True positional read so the file-content emit path stays
     * `O(CHUNK)` on Android — never materialises the whole DSLR JPEG
     * (the original OOM). `RandomAccessFile.seek` + a single
     * `CHUNK`-sized buffer; the final chunk is trimmed to the bytes
     * actually read. Correctness-by-construction here (no Android SDK
     * in the agent build env) — verified in Android Studio per the PR's
     * smoke-test ask.
     */
    override fun readBytesRange(filePath: String, offset: Long, length: Int): ByteArray? {
        val file = resolve(filePath) ?: return null
        if (!file.exists() || !file.isFile) return null
        return try {
            java.io.RandomAccessFile(file, "r").use { raf ->
                if (offset >= raf.length()) return ByteArray(0)
                raf.seek(offset)
                val buf = ByteArray(length)
                var read = 0
                while (read < length) {
                    val n = raf.read(buf, read, length - read)
                    if (n < 0) break
                    read += n
                }
                if (read == length) buf else buf.copyOf(read)
            }
        } catch (e: IOException) {
            Log.e(TAG, "IOException ranged-reading ${file.absolutePath}", e)
            null
        }
    }

    /**
     * True positional write so the file-content *read* path stays
     * `O(CHUNK)` on Android — the P2 manifest applier reassembles a
     * DSLR JPEG one decrypted chunk at a time into a temp file rather
     * than buffering the whole file in heap (the read-side mirror of
     * the original OOM). `RandomAccessFile.seek` + a single
     * `CHUNK`-sized buffer. Correctness-by-construction here (no
     * Android SDK in the agent build env) — verified in Android Studio
     * per the PR's smoke-test ask.
     */
    override fun writeBytesRange(filePath: String, offset: Long, bytes: ByteArray) {
        val file = resolveForWrite(filePath)
        val parentDir = file.parentFile
        if (parentDir != null && !parentDir.exists()) parentDir.mkdirs()
        try {
            java.io.RandomAccessFile(file, "rw").use { raf ->
                raf.seek(offset)
                raf.write(bytes)
            }
        } catch (e: IOException) {
            Log.e(TAG, "IOException ranged-writing ${file.absolutePath}", e)
            throw e
        }
    }

    /** Atomic O(1) rename so the P2 promote step stays `O(CHUNK)`. */
    override fun moveFile(fromPath: String, toPath: String) {
        // A source outside the root holds no bytes of this store, so it is the absent case below.
        val from = resolve(fromPath) ?: return
        // ⚠⚠ Absent source is the ORDINARY case, not an error: `File.Data` is `OnDemand`, so a
        // synced file whose bytes were never fetched has nothing here and the move is metadata-only.
        // Without this, `renameTo` fails and the fallback below opens a file that does not exist and
        // throws — inside `MoveFileImplementation`, after it has detached the row from its old parent
        // and before it saves the destination, leaving the file in neither listing.
        // ⚠ Before `to.delete()` below, so retrying a move that already relocated the bytes cannot
        // delete the only copy and then fail.
        // Every other implementation already returns here (`JvmFileDatabase`, `IosFileDatabase`,
        // `InMemoryFileDatabase`, and the interface default); this one was the outlier.
        if (!from.exists() || !from.isFile) return
        // ⚠ Resolved only once there are bytes to move: `MoveFileImplementation` has already detached
        // the row by now, so a metadata-only move must not start throwing here.
        val to = resolveForWrite(toPath)
        // A path such as `/folder/.` normalises to a real directory. An empty one left behind by a
        // folder move may be replaced; one holding files, possibly this source, may not.
        if (to.isDirectory && to.list()?.isNotEmpty() != false) {
            throw RefusedFilePathException(toPath, "names a directory that holds files")
        }
        to.parentFile?.let { if (!it.exists()) it.mkdirs() }
        if (to.exists()) to.delete()
        if (!from.renameTo(to)) {
            // Cross-device or other rename failure: fall back to a
            // streamed copy (still bounded — Java's transferTo / 8K
            // buffer, never the whole file in heap) then delete source.
            from.inputStream().use { input ->
                to.outputStream().use { output -> input.copyTo(output) }
            }
            from.delete()
        }
    }

    /**
     * A directory **beside** the content root, which no logical path resolves into, and on its volume
     * (`<dataDir>/content.incoming`).
     */
    private val incoming: IncomingFiles = object : IncomingFiles {
        private fun directory(): File = contentRoot().let { File(it.parentFile, it.name + INCOMING_SUFFIX) }

        private fun file(name: String): File {
            IncomingFiles.requireName(name)
            return File(directory(), name)
        }

        override fun writeRange(name: String, offset: Long, bytes: ByteArray) {
            val file = file(name)
            val directory = file.parentFile!!
            if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
                throw IOException("Could not create the incoming directory")
            }
            RandomAccessFile(file, "rw").use { raf ->
                raf.seek(offset)
                raf.write(bytes)
            }
        }

        override fun size(name: String): Long? = file(name).takeIf { it.isFile }?.length()

        override fun readRange(name: String, offset: Long, length: Int): ByteArray? {
            val file = file(name).takeIf { it.isFile } ?: return null
            return RandomAccessFile(file, "r").use { raf ->
                val available = (raf.length() - offset).coerceIn(0L, length.toLong()).toInt()
                ByteArray(available).also {
                    raf.seek(offset)
                    raf.readFully(it)
                }
            }
        }

        /**
         * ⚠⚠ One rename, which on this volume replaces: the destination holds the old file or the new one,
         * never neither. Not [moveFile], which deletes the destination first.
         */
        override fun moveInto(name: String, toPath: String): Boolean {
            val from = file(name)
            if (!from.isFile) return false
            val to = resolveForWrite(toPath)
            if (to.isDirectory) throw RefusedFilePathException(toPath, "names a directory")
            to.parentFile?.let { if (!it.exists()) it.mkdirs() }
            if (!from.renameTo(to)) throw IOException("Could not move an incoming file into place")
            return true
        }

        override fun availableSpaceBytes(): Long? = this@AndroidFileDatabaseImpl.availableSpaceBytes()

        override fun delete(name: String) {
            file(name).takeIf { it.isFile }?.delete()
        }

        override fun deleteWrittenBefore(epochMs: Long) {
            directory().listFiles()?.forEach { if (it.isFile && it.lastModified() < epochMs) it.delete() }
        }
    }

    override fun incomingFiles(): IncomingFiles = incoming

    override fun deleteFile(filePath: String) {
        val file = resolve(filePath) ?: return
        if (file.exists() && file.isFile) file.delete()
    }

    // `resolve` answers only for a path strictly inside the root, so this cannot reach the root itself.
    override fun deleteTree(directoryPath: String): Boolean {
        val directory = resolve(directoryPath) ?: return false
        return !directory.exists() || deleteWithoutFollowingLinks(directory)
    }

    /**
     * ⚠⚠ `deleteRecursively` follows a link to a directory and empties its target, which can be outside the root.
     * A link is removed here, and what it points at is never touched.
     */
    private fun deleteWithoutFollowingLinks(file: File): Boolean {
        if (!isLink(file) && file.isDirectory) {
            file.listFiles()?.forEach { if (!deleteWithoutFollowingLinks(it)) return false }
        }
        return file.delete() || !file.exists() && !isLink(file)
    }

    /** API 24 has no `Files.isSymbolicLink`: a link is a name whose canonical path is not its own. */
    private fun isLink(file: File): Boolean {
        val parent = file.absoluteFile.parentFile?.canonicalFile ?: return false
        val named = File(parent, file.name)
        return named.canonicalFile != named
    }

    override fun localPath(filePath: String): String? = resolve(filePath)?.takeIf { it.isFile }?.absolutePath

    /** ⚠ `File.lastModified()` returns `0L` for an absent file — mapped to null. */
    override fun lastModifiedMs(filePath: String): Long? {
        val file = resolve(filePath) ?: return null
        if (!file.exists() || !file.isFile) return null
        return file.lastModified().takeIf { it > 0L }
    }

    /** ⚠⚠ A full disk is `0`, not unknown: unknown switches the free-disk floor off. A volume without a size is unknown. */
    override fun availableSpaceBytes(): Long? =
        context.filesDir.let { dir -> dir.usableSpace.takeIf { it > 0L || dir.totalSpace > 0L } }

    /**
     * Takes a **host** path, the `fileId` of a [FileByteArrayDto] this store produced, rather than
     * a logical one, so it cannot go through [resolve]. It holds the same line: nothing outside the
     * content root is opened and handed across IPC, which keeps Control's database out of reach.
     */
    override fun getFile(androidInternalFilePath: String): File? {
        val root = try {
            contentRoot().normalize()
        } catch (e: IOException) {
            Log.e(TAG, "Content root unavailable", e)
            return null
        }
        val file = File(androidInternalFilePath).normalize()
        if (!file.isStrictlyInside(root)) {
            Log.w(TAG, "Refused a file path outside the content root")
            return null
        }

        return try {
            if (file.exists() && file.isFile && file.canRead()) {
                return file
            } else {
                if (!file.exists()) {
                    Log.w(TAG, "File not found: ${file.absolutePath}")
                } else if (!file.isFile) {
                    Log.w(TAG, "Path is a directory, not a file, cannot read: ${file.absolutePath}")
                } else if (!file.canRead()) {
                    Log.w(TAG, "File cannot be read (permissions?): ${file.absolutePath}")
                }
                null
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException reading from ${file.absolutePath}", e)
            null
        } catch (e: IOException) { // Catches FileNotFoundException as it's a subclass
            Log.e(TAG, "IOException reading from ${file.absolutePath}", e)
            null
        }
    }
}