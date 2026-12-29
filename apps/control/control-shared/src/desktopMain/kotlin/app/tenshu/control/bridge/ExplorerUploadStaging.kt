package app.tenshu.control.bridge

import org.tenshu.core.TResult
import org.tenshu.core.common.content.LargestSegmentedContentBytes
import org.tenshu.core.common.util.FileContentChunkSizeBytes
import org.tenshu.core.common.util.wholeFileHashOfStream
import org.tenshu.core.file.system.FileSystem
import org.tenshu.core.file.system.replaceSourceFile
import org.tenshu.core.file.system.uploadSourceFile
import org.tenshu.file.proxy.OfferedSourceFiles
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.UUID

/**
 * Where an upload from the Explorer folder waits while it goes to the realm (desktop-windows-port.md §7.10,
 * `file-streaming-upload.md` §6m): a private copy of the user's file, made while the file is held unshared and hashed on
 * the way, then handed to the desktop's by-name upload and read by range. Never read into memory whole.
 *
 * ⚠⚠ A copy, not the user's file where it lies: the user's file is held unshared only while it is copied (and again,
 * briefly, while it is checked and marked), never for the length of an upload, which for a file of several GiB is hours
 * on a home line. The copy is also the snapshot: what reaches the realm is exactly what was hashed, however the user's
 * file changes meanwhile.
 *
 * Private to this Control's Explorer integration: nothing else stages here, and a name is offered to the op only for the
 * length of its one upload ([OfferedSourceFiles.offering]), so no other app can have it uploaded.
 */
internal class ExplorerUploadStaging(private val dir: Path) {

    /** A staged copy: its path, its length, and its whole-file hash (the realm's `contentHash` of these bytes). */
    class Staged(val name: String, val path: Path, val size: Long, val hash: String)

    /**
     * Copies everything [read] yields (`-1` at the end, the `InputStream.read` shape) into a new staged file, folding the
     * whole-file hash on the way. ⚠ The copy is removed if anything fails.
     */
    fun stage(read: (ByteArray) -> Int): Staged {
        Files.createDirectories(dir)
        val name = UUID.randomUUID().toString()
        val path = dir.resolve(name)
        try {
            FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { out ->
                val (size, hash) = copyHashing(read) { bytes, length ->
                    val buffer = ByteBuffer.wrap(bytes, 0, length)
                    while (buffer.hasRemaining()) out.write(buffer)
                }
                return Staged(name, path, size, hash)
            }
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(path) }
            throw t
        }
    }

    /** Whether the volume the copies go to has room for one of [size] bytes, with [MARGIN_BYTES] to spare. */
    fun hasRoomFor(size: Long): Boolean {
        Files.createDirectories(dir)
        return Files.getFileStore(dir).usableSpace >= size + MARGIN_BYTES
    }

    fun discard(staged: Staged) {
        runCatching { Files.deleteIfExists(staged.path) }
    }

    /**
     * Removes every copy left here. ⚠ Only when no upload of this integration is running: at its start, before the first
     * write. What a crash leaves is otherwise never removed.
     */
    fun sweep() {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return
        runCatching {
            Files.list(dir).use { entries -> entries.toList() }.forEach { runCatching { Files.deleteIfExists(it) } }
        }
    }

    /** Uploads [staged] as a new file `parent/name`, by name and read by range. */
    suspend fun upload(
        fileSystem: FileSystem,
        offered: OfferedSourceFiles,
        staged: Staged,
        parent: String,
        name: String,
        modifiedAtMillis: Long?,
    ): TResult<org.tenshu.core.Data?> =
        offered.offering(staged.name, { open(staged) }) {
            fileSystem.uploadSourceFile(parent, name, uri = staged.name, sourceModifiedAt = modifiedAtMillis)
        }

    /** Uploads [staged] over the realm's `parent/name`, by name and read by range. */
    suspend fun replace(
        fileSystem: FileSystem,
        offered: OfferedSourceFiles,
        staged: Staged,
        parent: String,
        name: String,
    ): TResult<org.tenshu.core.Data?> =
        offered.offering(staged.name, { open(staged) }) {
            fileSystem.replaceSourceFile(parent, name, uri = staged.name)
        }

    /** [staged], opened for reading. */
    fun open(staged: Staged): SeekableByteChannel = Files.newByteChannel(staged.path, StandardOpenOption.READ)

    companion object {
        /**
         * The largest file the Explorer folder uploads: the desktop's `LargestUpload` (segmented content), the same as
         * the Finder bridge's. ⚠ The op checks it again against its own context; this one keeps a larger file from
         * being copied first.
         */
        const val MAX_UPLOAD_BYTES: Long = LargestSegmentedContentBytes

        /** Room left on the volume after a copy, so staging never fills a disk to the last byte. */
        const val MARGIN_BYTES: Long = 512L * 1024 * 1024

        fun admits(size: Long): Boolean = size in 0..MAX_UPLOAD_BYTES

        /**
         * Hands everything [read] yields to [write] as it comes, and answers how many bytes there were and their
         * whole-file hash, folded on the way. One read buffer in memory, whatever the length: a `Long` count.
         */
        inline fun copyHashing(read: (ByteArray) -> Int, write: (ByteArray, Int) -> Unit): Pair<Long, String> {
            var total = 0L
            val hash = wholeFileHashOfStream { into ->
                val n = read(into)
                if (n > 0) {
                    write(into, n)
                    total += n
                }
                n
            }
            return total to hash
        }

        /**
         * A sequential reader (the [stage] shape) over [size] bytes that [readRange] answers by position, a block of
         * [blockBytes] at a time: one positional read per block, however small the reads asked of it.
         * ⚠ A read that answers short or nothing before [size] is reached throws: the file changed under the copy.
         */
        fun rangeReader(
            size: Long,
            blockBytes: Int = FileContentChunkSizeBytes,
            readRange: (offset: Long, length: Int) -> ByteArray?,
        ): (ByteArray) -> Int {
            var position = 0L
            var block = ByteArray(0)
            var inBlock = 0
            return reader@{ into ->
                if (inBlock == block.size) {
                    if (position >= size) return@reader -1
                    val want = minOf(blockBytes.toLong(), size - position).toInt()
                    val next = readRange(position, want)
                    check(next != null && next.size == want) { "read ${next?.size} of $want bytes at $position" }
                    block = next
                    inBlock = 0
                    position += want
                }
                val n = minOf(into.size, block.size - inBlock)
                block.copyInto(into, 0, inBlock, inBlock + n)
                inBlock += n
                n
            }
        }

        /** `[from, end)` of [channel] handed to [deliver] [chunkBytes] at a time, at 64-bit offsets. */
        fun deliverRange(
            channel: SeekableByteChannel,
            from: Long,
            end: Long,
            chunkBytes: Int,
            deliver: (offset: Long, bytes: ByteArray) -> Unit,
        ) {
            var offset = from
            while (offset < end) {
                val next = minOf(offset + chunkBytes, end)
                val bytes = readAt(channel, offset, (next - offset).toInt()) ?: error("the copy ended at $offset, before $end")
                deliver(offset, bytes)
                offset = next
            }
        }

        /** [length] bytes at [offset], or `null` when the file ends first. */
        private fun readAt(channel: SeekableByteChannel, offset: Long, length: Int): ByteArray? {
            val buffer = ByteBuffer.allocate(length)
            channel.position(offset)
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) < 0) return null
            }
            return buffer.array()
        }
    }
}
