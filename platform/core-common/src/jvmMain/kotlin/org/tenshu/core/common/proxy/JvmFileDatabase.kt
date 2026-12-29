package org.tenshu.core.common.proxy

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.text.Normalizer
import org.tenshu.core.TByteArray
import org.tenshu.core.common.impl.TByteArrayDto

/**
 * The **durable, disk-backed** JVM [FileDatabase]: file content bytes live as plain
 * files under a caller-chosen [root], so cached plaintext survives a process
 * restart instead of dying with it.
 *
 * **Two consumers, one implementation**: the hub
 * (`hub-hardware-and-management-service.md` §12 — a keep-everything replica whose
 * content must survive restarts *and* relay loss) and desktop Control, which would
 * otherwise re-fetch every decrypted byte from the relay after each launch (iOS's
 * counterpart is `IosFileDatabase`).
 *
 * ⚠ Android keeps [AndroidFileDatabaseImpl]: it resolves paths under
 * `<dataDir>/content` and exposes `getFile` for `FileByteArrayDto`'s lazy reads, so
 * it is a genuinely different class rather than this one with a different root.
 *
 * Semantics match [AndroidFileDatabaseImpl] (the other real-filesystem impl), with
 * two contract points that are load-bearing for the offline keeper:
 *
 *  - **A 0-byte file is present, not absent.** [fileSize] returns `0L` (non-null)
 *    for an existing empty file and [readBytes] returns an empty (non-null)
 *    payload, so the keeper's `fileSize(path) != null` "has local bytes" probe
 *    never re-selects an already-fetched empty file (an empty write is not an
 *    absence). [writeBytesRange] therefore *creates* the
 *    file even for a zero-length write — the manifest applier's 0-chunk-payload
 *    reassembly must materialise an empty temp file for [moveFile] to promote.
 *  - **Bounded-memory range IO.** [readBytesRange]/[writeBytesRange] are true
 *    positional `RandomAccessFile` ops so the content emit/reassembly paths stay
 *    `O(CHUNK)`; nothing is held resident (no in-RAM content cache — the disk is
 *    the store).
 *
 * All paths are confined to [root]: logical `FileDatabase` paths are realm file
 * paths (`/Photos/img.jpg`) plus internal temp/namespace siblings; anything that
 * escapes the content root after normalisation is rejected. The content at rest
 * is **plaintext** (retention-model tier 3); the at-rest answer differs by
 * deployment — full-disk encryption on the data dir's disk for the hub (LUKS,
 * `docs/how-to/hub-pi-deploy.md`, threat-model §8.15 / T-C-17), and the desktop
 * OS's own protection (FileVault et al.) for a user's machine, where A21 already
 * records the same posture for the `objects.db` replica sitting beside it.
 *
 * ⚠ Nothing evicts. Growth is bounded only by free disk on every platform — the
 * "max local data" ceiling + LRU is unbuilt everywhere (`retention-quota-model.md`
 * tier 3).
 */
class JvmFileDatabase(
    private val root: File,
    /**
     * Puts a fetched file on the disk before it gets its name. ⚠⚠ Without it a power cut can leave the name with none or
     * half of the bytes, and presence is all the offline keeper asks, so that file is never fetched again. `null` (desktop,
     * whose copy is a cache) leaves it to the system: on macOS a sync costs milliseconds, for every thumbnail.
     */
    private val syncBeforeMove: ((FileChannel) -> Unit)? = null,
) : FileDatabase {

    init {
        root.mkdirs()
    }

    /**
     * The directory every logical path resolves under.
     *
     * ⚠ Exposed for one purpose: a store that must sit **beside** the content root — never inside
     * it, where a logical path could name it — and in whichever data directory this process was
     * given. Desktop Control and the hub bind this class at different roots; a sibling placed by
     * the bound instance follows both, where one placed by a path helper follows only the first.
     */
    val rootDirectory: File get() = root

    /**
     * Maps a logical FileDatabase path onto a real file under [root], rejecting
     * anything that would escape it (`..` traversal). `File(root, "/x")` already
     * resolves the leading slash relative to [root]; the normalized-prefix check
     * is the backstop.
     */
    private fun resolve(filePath: String): File {
        require(filePath.isNotBlank()) { "File path cannot be blank." }
        val resolved = File(root, filePath).normalize()
        if (resolved.path != root.path && !resolved.path.startsWith(root.path + File.separator)) {
            throw RefusedFilePathException(filePath)
        }
        return resolved
    }

    override fun writeRawByteArray(filePath: String, bytes: ByteArray) {
        val file = resolve(filePath)
        if (file.isDirectory) {
            throw IOException("Cannot write file. Path '$filePath' is a directory.")
        }
        file.parentFile?.let { parent ->
            if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
                throw IOException("Failed to create parent directory: ${parent.absolutePath}")
            }
            if (parent.isFile) {
                throw IOException("Parent path is a file, not a directory: ${parent.absolutePath}")
            }
        }
        file.outputStream().use { it.write(bytes) }
    }

    override fun writeByteArray(filePath: String, bytes: TByteArray) {
        writeRawByteArray(filePath, bytes.get())
    }

    override fun readBytes(filePath: String): TByteArray? {
        val file = resolve(filePath)
        if (!file.exists() || !file.isFile || !file.canRead()) return null
        return TByteArrayDto(file.readBytes())
    }

    /** O(1) length; `0L` (non-null) for an existing empty file, null only when absent. */
    override fun fileSize(filePath: String): Long? {
        val file = resolve(filePath)
        return if (file.exists() && file.isFile) file.length() else null
    }

    override fun readBytesRange(filePath: String, offset: Long, length: Int): ByteArray? {
        val file = resolve(filePath)
        if (!file.exists() || !file.isFile) return null
        RandomAccessFile(file, "r").use { raf ->
            if (offset >= raf.length()) return ByteArray(0)
            raf.seek(offset)
            val buf = ByteArray(length)
            var read = 0
            while (read < length) {
                val n = raf.read(buf, read, length - read)
                if (n < 0) break
                read += n
            }
            return if (read == length) buf else buf.copyOf(read)
        }
    }

    override fun writeBytesRange(filePath: String, offset: Long, bytes: ByteArray) {
        val file = resolve(filePath)
        file.parentFile?.let { if (!it.exists()) it.mkdirs() }
        // "rw" creates the file on open — a zero-length write at offset 0 still
        // materialises an (empty) file, which the 0-byte round trip depends on.
        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(offset)
            raf.write(bytes)
        }
    }

    /** Atomic O(1) rename (streamed-copy fallback), replacing the target if present. */
    override fun moveFile(fromPath: String, toPath: String) {
        val from = resolve(fromPath)
        if (!from.exists() || !from.isFile) return
        moveOnto(from, toPath)
    }

    /** [from], a file that exists, on this volume or not, becomes the file at [toPath]. */
    private fun moveOnto(from: File, toPath: String) {
        val to = resolve(toPath)
        to.parentFile?.let { if (!it.exists()) it.mkdirs() }
        syncBeforeMove?.let { sync -> FileChannel.open(from.toPath(), StandardOpenOption.WRITE).use(sync) }
        // ⚠⚠ "/report.pdf" and "/Report.pdf" are one file to a Mac's or a Windows PC's disk: deleting the target would
        // delete what is being moved.
        val isRespelled = to.exists() && Files.isSameFile(from.toPath(), to.toPath())
        if (!isRespelled && to.exists()) to.delete()
        if (!from.renameTo(to)) {
            // ⚠⚠ Copied onto itself it would be emptied. Under its old spelling the new name finds it as well.
            if (isRespelled) return
            from.inputStream().use { input ->
                to.outputStream().use { output -> input.copyTo(output) }
            }
            from.delete()
        }
    }

    override fun deleteFile(filePath: String) {
        val file = resolve(filePath)
        if (file.exists() && file.isFile) file.delete()
    }

    /**
     * A directory **beside** [root], which no logical path resolves into, and on its volume.
     * ⚠ Named after the root, so two stores under one parent (a test's, the hub's) do not share it.
     */
    private val incoming: IncomingFiles by lazy {
        val directory = File(root.absoluteFile.parentFile, root.name + INCOMING_SUFFIX)
        object : IncomingFiles {
            private fun file(name: String): File {
                IncomingFiles.requireName(name)
                return File(directory, name)
            }

            override fun writeRange(name: String, offset: Long, bytes: ByteArray) {
                val file = file(name)
                if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
                    throw IOException("Failed to create ${directory.absolutePath}")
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
             * ⚠⚠ One rename that replaces: the destination holds the old file or the new one, never
             * neither, and a move that fails leaves the old one. [moveOnto] deletes first, and is only
             * the way out for a volume that cannot rename atomically.
             */
            override fun moveInto(name: String, toPath: String): Boolean {
                val from = file(name)
                if (!from.isFile) return false
                val to = resolve(toPath)
                if (to.isDirectory) throw IOException("Cannot store a file. Path '$toPath' is a directory.")
                to.parentFile?.let { if (!it.exists()) it.mkdirs() }
                syncBeforeMove?.let { sync -> FileChannel.open(from.toPath(), StandardOpenOption.WRITE).use(sync) }
                try {
                    Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (_: AtomicMoveNotSupportedException) {
                    moveOnto(from, toPath)
                }
                return true
            }

            override fun delete(name: String) {
                file(name).takeIf { it.isFile }?.delete()
            }

            override fun deleteWrittenBefore(epochMs: Long) {
                directory.listFiles()?.forEach { if (it.isFile && it.lastModified() < epochMs) it.delete() }
            }
        }
    }

    override fun incomingFiles(): IncomingFiles = incoming

    /** ⚠ Compared in one Unicode form: a Mac can hand out "é" in another one than it was given. */
    override fun storedPath(filePath: String): String? = try {
        fun nfc(path: Path) = Normalizer.normalize(path.joinToString("/", prefix = "/"), Normalizer.Form.NFC)
        val stored = nfc(root.toPath().toRealPath().relativize(resolve(filePath).toPath().toRealPath()))
        val named = nfc(root.normalize().toPath().relativize(resolve(filePath).toPath()))
        if (stored == named) filePath else stored
    } catch (_: IOException) {
        null
    }

    override fun localPath(filePath: String): String? = try {
        resolve(filePath).takeIf { it.isFile }?.absolutePath
    } catch (_: RefusedFilePathException) {
        null
    }

    override fun isSameFile(filePath: String, otherPath: String): Boolean = filePath == otherPath || try {
        Files.isSameFile(resolve(filePath).toPath(), resolve(otherPath).toPath())
    } catch (_: IOException) {
        false
    }

    override fun deleteTree(directoryPath: String): Boolean {
        val directory = resolve(directoryPath)
        if (directory == root.normalize()) return false
        return !directory.exists() || deleteWithoutFollowingLinks(directory)
    }

    /**
     * ⚠⚠ `deleteRecursively` follows a link to a directory and empties its target, which can be outside the root.
     * A link is removed here, and what it points at is never touched.
     */
    private fun deleteWithoutFollowingLinks(file: File): Boolean {
        if (!isLinkOrReparsePoint(file) && file.isDirectory) {
            file.listFiles()?.forEach { if (!deleteWithoutFollowingLinks(it)) return false }
        }
        return file.delete() || !file.exists() && !isLinkOrReparsePoint(file)
    }

    /** ⚠ `File.lastModified()` returns `0L` for an absent file — mapped to null. */
    override fun lastModifiedMs(filePath: String): Long? {
        val file = resolve(filePath)
        if (!file.exists() || !file.isFile) return null
        return file.lastModified().takeIf { it > 0L }
    }

    /** ⚠⚠ A full disk is `0`, not unknown: unknown switches the free-disk floor off. A volume without a size is unknown. */
    override fun availableSpaceBytes(): Long? = root.usableSpace.takeIf { it > 0L || root.totalSpace > 0L }

    private companion object {
        const val INCOMING_SUFFIX = ".incoming"
    }
}
