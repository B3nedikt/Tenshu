package app.tenshu.control.bridge

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

/**
 * The Linux mount's read cache (`docs/proposals/desktop-linux-file-manager.md` §3.5): what a read fetched from the
 * content stream, kept in fixed-size chunks so the next read of the same range does not fetch again.
 *
 * ⚠⚠ **Encrypted and authenticated, never plaintext.** Each chunk is AES-256-GCM under a key only Control holds
 * (kept in the device's secret store, A21), with the content's identity, its size and the chunk's index as
 * associated data. Mode `0700` stops other users, not this one: any same-user process can edit this directory while
 * Control is stopped, so a chunk that fails to open, or opens to the wrong length, is deleted and fetched again,
 * never served (§7 (b)). File names are a keyed hash of the identity, so the directory does not say which files
 * the user has.
 *
 * Chunks are evicted least recently used first once the cache passes its budget, except those of content [keep]
 * names (*Keep on this device*, F4), which stay whatever they cost and are not counted against the budget: the rest
 * has the whole budget beside them. A chunk is fetched whole, so a read downloads at
 * most [CHUNK] - 1 bytes it did not ask for at each end.
 *
 * [identity] names content, not a path: two rows with the same content hash share chunks. The caller chooses it
 * so that it changes whenever the bytes do.
 */
internal class LinuxDriveCache(
    private val dir: Path,
    key: ByteArray,
    private val budgetBytes: Long,
    private val log: (String) -> Unit = {},
) {
    init {
        require(key.size == 32) { "the cache key is 32 bytes" }
    }

    private val encryptionKey = SecretKeySpec(derive(key, "tenshu-drive-cache/aes"), "AES")
    private val namingKey = SecretKeySpec(derive(key, "tenshu-drive-cache/names"), "HmacSHA256")
    private val random = SecureRandom()

    private class Entry(val bytes: Long, @Volatile var lastUse: Long)

    private val entries = ConcurrentHashMap<Path, Entry>()
    private val used = AtomicLong()
    /** The part of [used] that is kept content's, which the budget does not count. */
    private val keptUsed = AtomicLong()
    private val useClock = AtomicLong()

    /** Two reads of one chunk fetch it once; striped, so the lock table stays small. */
    private val locks = Array(64) { Mutex() }

    /**
     * The last few chunks opened, decrypted, in memory: the kernel reads 128 KiB at a time, so a sequential read
     * would otherwise decrypt each 1 MiB chunk eight times. Control's heap holds plaintext anyway; the disk never does.
     */
    private val recent = object : LinkedHashMap<Path, ByteArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Path, ByteArray>?) = size > RECENT_CHUNKS
    }

    /** The chunk folders of the content kept on this device: never evicted. */
    @Volatile private var kept: Set<String> = emptySet()

    /** What [read] fetched from the network since this cache was made, for logs and tests. */
    val fetchedBytes = AtomicLong()

    init {
        createPrivateDirectory(dir)
        // What an earlier run left counts against the budget; oldest first by file time.
        Files.walk(dir).use { files ->
            files.filter { it.isRegularFile() }.toList().also { all ->
                // A chunk whose write was cut short never became a chunk.
                all.filter { it.fileName.toString().endsWith(".part") }.forEach { runCatching { Files.deleteIfExists(it) } }
            }.filterNot { it.fileName.toString().endsWith(".part") }.sortedBy { Files.getLastModifiedTime(it).toMillis() }.forEach { file ->
                val size = Files.size(file)
                entries[file] = Entry(size, useClock.incrementAndGet())
                used.addAndGet(size)
            }
        }
    }

    /** Bytes the cache holds on disk. */
    val usedBytes: Long get() = used.get()

    /**
     * [length] bytes at [offset] of the content [identity], [size] bytes long: from the cache where it has them, else
     * through [fetch] (offset, length → exactly those bytes), which are then kept. Shorter only at the end.
     */
    suspend fun read(
        identity: String,
        size: Long,
        offset: Long,
        length: Int,
        fetch: suspend (offset: Long, length: Int) -> ByteArray,
    ): ByteArray {
        if (offset >= size || length <= 0) return ByteArray(0)
        val end = minOf(size, offset + length)
        val out = ByteArray((end - offset).toInt())
        var position = offset
        while (position < end) {
            val index = position / CHUNK
            val chunk = chunk(identity, size, index, fetch)
            val from = (position - index * CHUNK).toInt()
            val count = minOf(chunk.size - from, (end - position).toInt())
            // A chunk of the wrong length would leave the loop where it is, and the reading program waiting forever.
            check(count > 0) { "chunk $index of $size bytes has ${chunk.size}" }
            System.arraycopy(chunk, from, out, (position - offset).toInt(), count)
            position += count
        }
        return out
    }

    /**
     * The content kept on this device, all of it, replacing the last set: its chunks are not evicted, and are not
     * counted against the budget, so keeping more than the budget leaves the rest its whole budget still.
     */
    @Synchronized
    fun keep(identities: Set<String>) {
        kept = identities.mapTo(HashSet(), ::name)
        recountKept()
    }

    private fun isKept(file: Path) = file.parent.fileName.toString() in kept

    private fun recountKept() {
        val kept = kept
        keptUsed.set(entries.entries.sumOf { (file, entry) -> if (file.parent.fileName.toString() in kept) entry.bytes else 0L })
    }

    /** How much of [identity], [size] bytes long, is here: none of it, some chunks, or every one. */
    fun holds(identity: String, size: Long): Holding {
        if (size <= 0) return Holding.WHOLE
        val folder = dir.resolve(name(identity))
        val count = (size + CHUNK - 1) / CHUNK
        var present = 0L
        for (index in 0 until count) if (entries.containsKey(folder.resolve(index.toString()))) present++
        return when (present) {
            0L -> Holding.NONE
            count -> Holding.WHOLE
            else -> Holding.PART
        }
    }

    enum class Holding { NONE, PART, WHOLE }

    /** Forgets [identity]'s chunks: its content changed or went from the realm, or the user freed its space. */
    fun drop(identity: String) {
        val folder = dir.resolve(name(identity))
        synchronized(recent) { recent.keys.removeIf { it.parent == folder } }
        if (!folder.isDirectory()) return
        Files.list(folder).use { files -> files.toList() }.forEach(::delete)
        runCatching { Files.deleteIfExists(folder) }
    }

    /** Deletes everything: the switch went off, or the key the chunks were made under is gone. */
    fun clear() {
        entries.keys.toList().forEach(::delete)
        if (Files.exists(dir)) Files.walk(dir).use { it.sorted(Comparator.reverseOrder()).toList() }.forEach {
            if (it != dir) runCatching { Files.deleteIfExists(it) }
        }
        entries.clear()
        synchronized(recent) { recent.clear() }
        used.set(0)
        keptUsed.set(0)
    }

    private suspend fun chunk(identity: String, size: Long, index: Long, fetch: suspend (Long, Int) -> ByteArray): ByteArray {
        val expected = minOf(CHUNK, size - index * CHUNK).toInt()
        val file = dir.resolve(name(identity)).resolve(index.toString())
        val aad = associatedData(identity, size, index)
        val lock = locks[Math.floorMod(file.hashCode(), locks.size)]
        synchronized(recent) { recent[file] }?.takeIf { it.size == expected }?.let { return it }
        return lock.withLock {
            (load(file, aad, expected) ?: fetch(index * CHUNK, expected).also { bytes ->
                check(bytes.size == expected) { "fetched ${bytes.size} bytes of chunk $index, expected $expected" }
                fetchedBytes.addAndGet(bytes.size.toLong())
                runCatching { store(file, aad, bytes) }.onFailure { log("drive-cache: could not keep a chunk: $it") }
            }).also { bytes -> synchronized(recent) { recent[file] = bytes } }
        }
    }

    private fun load(file: Path, aad: ByteArray, expected: Int): ByteArray? {
        if (!file.isRegularFile()) return null
        val plain = runCatching {
            val blob = Files.readAllBytes(file)
            check(blob.size > 1 + NONCE && blob[0] == FORMAT) { "not a chunk" }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, encryptionKey, GCMParameterSpec(128, blob, 1, NONCE))
            cipher.updateAAD(aad)
            cipher.doFinal(blob, 1 + NONCE, blob.size - 1 - NONCE)
        }.getOrNull()
        if (plain == null || plain.size != expected) {
            log("drive-cache: a cached chunk failed to open and was dropped")
            delete(file)
            return null
        }
        entries[file]?.lastUse = useClock.incrementAndGet()
        return plain
    }

    private fun store(file: Path, aad: ByteArray, plain: ByteArray) {
        createPrivateDirectory(file.parent)
        val nonce = ByteArray(NONCE).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, encryptionKey, GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        val sealed = cipher.doFinal(plain)
        val blob = ByteBuffer.allocate(1 + NONCE + sealed.size).put(FORMAT).put(nonce).put(sealed).array()
        val temp = file.resolveSibling("${file.fileName}.part")
        Files.write(temp, blob)
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        val kept = isKept(file)
        entries.put(file, Entry(blob.size.toLong(), useClock.incrementAndGet()))?.let {
            used.addAndGet(-it.bytes)
            if (kept) keptUsed.addAndGet(-it.bytes)
        }
        if (kept) keptUsed.addAndGet(blob.size.toLong())
        if (used.addAndGet(blob.size.toLong()) - keptUsed.get() > budgetBytes) evict()
    }

    /** What is not kept, down to nine tenths of the budget, least recently used first. */
    @Synchronized
    private fun evict() {
        val target = budgetBytes / 10 * 9
        // Counted again here, under the lock [keep] takes: a store racing a change of the kept set may have
        // counted its chunk on the wrong side.
        recountKept()
        if (used.get() - keptUsed.get() <= target) return
        val kept = kept
        for ((file, _) in entries.entries.filter { it.key.parent.fileName.toString() !in kept }.sortedBy { it.value.lastUse }) {
            if (used.get() - keptUsed.get() <= target) break
            delete(file)
        }
    }

    private fun delete(file: Path) {
        synchronized(recent) { recent.remove(file) }
        entries.remove(file)?.let {
            used.addAndGet(-it.bytes)
            if (isKept(file)) keptUsed.addAndGet(-it.bytes)
        }
        runCatching { Files.deleteIfExists(file) }
    }

    private fun name(identity: String): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(namingKey) }
        return HexFormat.of().formatHex(mac.doFinal(identity.encodeToByteArray()), 0, 16)
    }

    private fun associatedData(identity: String, size: Long, index: Long): ByteArray =
        "tenshu-drive-cache/1\n$identity\n$size\n$index".encodeToByteArray()

    companion object {
        /** 1 MiB: a file manager's 32 KiB sniff costs one chunk, a video's seek a few. */
        const val CHUNK = 1L shl 20
        private const val NONCE = 12
        private const val RECENT_CHUNKS = 8
        private const val FORMAT: Byte = 1

        /** The default budget: 5 GiB, or a quarter of the free space where there is less (§8 Q3). */
        fun defaultBudget(dir: Path): Long {
            val free = runCatching { Files.getFileStore(dir.parent ?: dir).usableSpace }.getOrDefault(Long.MAX_VALUE)
            return minOf(5L shl 30, maxOf(64L shl 20, free / 4))
        }

        private fun derive(key: ByteArray, label: String): ByteArray =
            Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(label.encodeToByteArray())

        private fun createPrivateDirectory(path: Path) {
            if (path.isDirectory()) return
            runCatching {
                Files.createDirectories(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
            }.getOrElse { Files.createDirectories(path) }
        }
    }
}
