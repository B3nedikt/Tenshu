package app.tenshu.control.bridge

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.HexFormat
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

/**
 * The Linux mount's staging (`docs/proposals/desktop-linux-file-manager.md` §3.6, F3): the new bytes of a file being
 * written through the mount, held until the realm has them.
 *
 * ⚠⚠ **Encrypted and authenticated, as the cache is** (§7 (b)): every chunk is AES-256-GCM under a key derived from
 * the cache's, with the staged file's id and the chunk's index as associated data. And because staging is what gets
 * **uploaded**, the GCM tag of every chunk written is remembered (in memory while Control runs, in the sealed record
 * across a restart): a chunk replaced by any other, an older one of the same file included, or deleted, fails, and
 * nothing of that file is uploaded. A same-user process that edits this directory can lose an edit, never plant one.
 *
 * A file is **sealed** once it is complete (its last writer closed it): the record names the realm path and the
 * version the edit was made from, so a later start can still upload it under the conflict rule. One never sealed was
 * cut off mid-write and is deleted at the next start, as is anything that fails to open.
 *
 * Also kept here, each one sealed file: the version last served at each path (§3.6 *"Last served at"*), and the
 * paths kept on this device (F4).
 */
internal class LinuxDriveStaging(private val dir: Path, key: ByteArray, private val log: (String) -> Unit = {}) {

    init {
        require(key.size == 32) { "the staging key is 32 bytes" }
        createPrivateDirectory(dir)
    }

    private val encryptionKey = SecretKeySpec(derive(key, "tenshu-drive-staging/aes"), "AES")
    private val random = SecureRandom()

    /** What a sealed file is: where it goes, what it was made from ([base] null: a new file), and its date. */
    data class Record(val path: String, val base: String?, val modifiedAtMillis: Long, val size: Long)

    /** One staged file. Not thread-safe on its own terms beyond its monitor: every call takes it. */
    inner class Staged internal constructor(val id: String, size: Long, tags: List<ByteArray?>) {
        private val folder = dir.resolve(id)
        private val tags = ArrayList(tags)

        var size: Long = size
            private set

        /** The chunk last touched, decrypted, and whether it differs from its file on disk. */
        private var current = -1
        private var currentBytes = ByteArray(0)
        private var currentDirty = false
        private var discarded = false

        @Synchronized
        fun write(offset: Long, bytes: ByteArray) {
            check(!discarded) { "staged file $id was discarded" }
            if (bytes.isEmpty()) return
            val end = offset + bytes.size
            if (end > size) extend(end)
            var position = offset
            while (position < end) {
                val index = (position / CHUNK).toInt()
                val chunk = load(index)
                val from = (position - index * CHUNK).toInt()
                val count = minOf(chunk.size - from, (end - position).toInt())
                System.arraycopy(bytes, (position - offset).toInt(), chunk, from, count)
                currentDirty = true
                position += count
            }
        }

        /** Up to [length] bytes at [offset]; fewer only at the end. */
        @Synchronized
        fun read(offset: Long, length: Int): ByteArray {
            check(!discarded) { "staged file $id was discarded" }
            if (offset >= size || length <= 0) return ByteArray(0)
            val end = minOf(size, offset + length)
            val out = ByteArray((end - offset).toInt())
            var position = offset
            while (position < end) {
                val index = (position / CHUNK).toInt()
                val chunk = load(index)
                val from = (position - index * CHUNK).toInt()
                val count = minOf(chunk.size - from, (end - position).toInt())
                System.arraycopy(chunk, from, out, (position - offset).toInt(), count)
                position += count
            }
            return out
        }

        /** Every byte, checked: what is uploaded. */
        @Synchronized
        fun readAll(): ByteArray {
            check(size <= Int.MAX_VALUE - 8) { "staged file $id is too large to upload whole" }
            return read(0, size.toInt())
        }

        @Synchronized
        fun truncate(newSize: Long) {
            check(!discarded) { "staged file $id was discarded" }
            require(newSize >= 0)
            if (newSize > size) return extend(newSize)
            if (newSize == size) return
            val keep = chunkCount(newSize)
            val partial = (newSize % CHUNK).toInt()
            // The last kept chunk, read at its old length before the size changes.
            val last = if (partial != 0) load(keep - 1).copyOf(partial) else null
            for (index in keep until tags.size) runCatching { Files.deleteIfExists(folder.resolve(index.toString())) }
            while (tags.size > keep) tags.removeAt(tags.size - 1)
            if (current >= keep) {
                current = -1
                currentDirty = false
            }
            size = newSize
            if (last != null) {
                current = keep - 1
                currentBytes = last
                currentDirty = true
            }
        }

        /** Puts the chunk held in memory on disk. */
        @Synchronized
        fun flush() {
            if (discarded || !currentDirty || current < 0) return
            store(current, currentBytes)
            currentDirty = false
        }

        /** Flushes, and writes the record that lets a later start upload this file. */
        @Synchronized
        fun seal(record: Record) {
            if (discarded) return
            check(record.size == size) { "sealing $size bytes as ${record.size}" }
            flush()
            val out = ByteArrayOutputStream()
            DataOutputStream(out).use { d ->
                d.writeInt(RECORD_FORMAT)
                d.writeUTF(record.path)
                d.writeBoolean(record.base != null)
                d.writeUTF(record.base.orEmpty())
                d.writeLong(record.modifiedAtMillis)
                d.writeLong(record.size)
                d.writeInt(tags.size)
                for (tag in tags) d.write(checkNotNull(tag) { "chunk without a tag" })
            }
            writeSealed(folder.resolve(RECORD), recordData(id), out.toByteArray())
        }

        /**
         * Forgets the record: the file is being written again, and a record naming chunks it no longer has would make
         * the next start drop it as tampered. Until it is sealed again, a crash loses this edit, as for any file open.
         */
        @Synchronized
        fun unseal() {
            runCatching { Files.deleteIfExists(folder.resolve(RECORD)) }
        }

        /** Deletes it; nothing of it is read again. */
        @Synchronized
        fun discard() {
            discarded = true
            currentBytes = ByteArray(0)
            deleteTree(folder)
        }

        private fun chunkLength(index: Int, of: Long = size) = minOf(CHUNK, of - index.toLong() * CHUNK).toInt()

        private fun load(index: Int): ByteArray {
            if (index == current) return currentBytes
            flush()
            val file = folder.resolve(index.toString())
            val tag = tags.getOrNull(index) ?: throw IllegalStateException("staged file $id has no chunk $index")
            val blob = Files.readAllBytes(file)
            check(blob.size > 1 + NONCE + TAG && blob[0] == FORMAT) { "staged chunk $index of $id is not one" }
            // ⚠ The tag remembered for this chunk, compared first: a well-formed chunk of another write is refused.
            check(MessageDigest.isEqual(tag, blob.copyOfRange(blob.size - TAG, blob.size))) { "staged chunk $index of $id was replaced" }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, encryptionKey, GCMParameterSpec(128, blob, 1, NONCE))
            cipher.updateAAD(chunkData(id, index))
            val plain = cipher.doFinal(blob, 1 + NONCE, blob.size - 1 - NONCE)
            check(plain.size == chunkLength(index)) { "staged chunk $index of $id has ${plain.size} bytes" }
            current = index
            currentBytes = plain
            currentDirty = false
            return plain
        }

        private fun store(index: Int, plain: ByteArray) {
            createPrivateDirectory(folder)
            val nonce = ByteArray(NONCE).also(random::nextBytes)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, encryptionKey, GCMParameterSpec(128, nonce))
            cipher.updateAAD(chunkData(id, index))
            val sealed = cipher.doFinal(plain)
            val blob = ByteBuffer.allocate(1 + NONCE + sealed.size).put(FORMAT).put(nonce).put(sealed).array()
            val file = folder.resolve(index.toString())
            val temp = folder.resolve("$index.part")
            Files.write(temp, blob)
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            while (tags.size <= index) tags.add(null)
            tags[index] = sealed.copyOfRange(sealed.size - TAG, sealed.size)
        }

        /** Grows to [newSize] with zeros: the partial last chunk is padded, new chunks are written whole. */
        private fun extend(newSize: Long) {
            val oldCount = chunkCount(size)
            val partial = (size % CHUNK).toInt()
            val grown = if (partial != 0) load(oldCount - 1).copyOf(chunkLength(oldCount - 1, newSize)) else null
            size = newSize
            if (grown != null) {
                current = oldCount - 1
                currentBytes = grown
                currentDirty = true
            }
            for (index in oldCount until chunkCount(newSize)) {
                flush()
                current = index
                currentBytes = ByteArray(chunkLength(index))
                currentDirty = true
                while (tags.size <= index) tags.add(null)
            }
        }
    }

    /** A new, empty staged file. */
    fun create(): Staged {
        val id = HexFormat.of().formatHex(ByteArray(16).also(random::nextBytes))
        createPrivateDirectory(dir.resolve(id))
        return Staged(id, 0, emptyList())
    }

    /**
     * Every sealed file an earlier run left, with its record. Anything else in the directory (a file never sealed,
     * one whose record fails to open or names chunks that are not there) is deleted.
     */
    fun recover(): List<Pair<Staged, Record>> {
        val out = ArrayList<Pair<Staged, Record>>()
        val entries = Files.list(dir).use { it.toList() }
        for (folder in entries) {
            val name = folder.fileName.toString()
            if (name in KEPT_FILES || name.removeSuffix(".part") in KEPT_FILES) continue
            val recovered = if (folder.isDirectory() && ID_SHAPE.matches(name)) runCatching { recoverOne(folder, name) }.getOrNull() else null
            if (recovered == null) {
                log("drive-staging: dropped '$name', which was never completed or failed to open")
                deleteTree(folder)
            } else {
                out += recovered
            }
        }
        return out
    }

    private fun recoverOne(folder: Path, id: String): Pair<Staged, Record>? {
        val data = readSealed(folder.resolve(RECORD), recordData(id)) ?: return null
        DataInputStream(ByteArrayInputStream(data)).use { d ->
            check(d.readInt() == RECORD_FORMAT)
            val path = d.readUTF()
            val hasBase = d.readBoolean()
            val base = d.readUTF().takeIf { hasBase }
            val modified = d.readLong()
            val size = d.readLong()
            val count = d.readInt()
            check(count == chunkCount(size)) { "record names $count chunks for $size bytes" }
            val tags = List(count) { ByteArray(TAG).also(d::readFully) }
            for (index in 0 until count) check(folder.resolve(index.toString()).isRegularFile())
            // Chunk files the record does not name (a truncate cut short) are not part of it.
            Files.list(folder).use { it.toList() }.forEach { f ->
                val n = f.fileName.toString()
                if (n != RECORD && (n.toIntOrNull()?.let { it >= count } != false)) runCatching { Files.deleteIfExists(f) }
            }
            val staged = Staged(id, size, tags)
            // Every chunk opened once, now: one that fails would otherwise fail its upload on every retry.
            var offset = 0L
            while (offset < size) offset += staged.read(offset, CHUNK.toInt()).size.also { check(it > 0) }
            return staged to Record(path, base, modified, size)
        }
    }

    /** The version last served at each path, as [saveServed] left it; empty if it fails to open. */
    fun loadServed(): Map<String, String> {
        val data = readSealed(dir.resolve(SERVED), servedData()) ?: return emptyMap()
        return runCatching {
            DataInputStream(ByteArrayInputStream(data)).use { d ->
                check(d.readInt() == RECORD_FORMAT)
                val count = d.readInt()
                LinkedHashMap<String, String>().apply { repeat(count) { put(d.readUTF(), d.readUTF()) } }
            }
        }.getOrElse { emptyMap() }
    }

    fun saveServed(served: Map<String, String>) {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { d ->
            d.writeInt(RECORD_FORMAT)
            d.writeInt(served.size)
            for ((path, version) in served) {
                d.writeUTF(path)
                d.writeUTF(version)
            }
        }
        writeSealed(dir.resolve(SERVED), servedData(), out.toByteArray())
    }

    /** The paths kept on this device (F4), as [savePins] left them; empty if they fail to open. */
    fun loadPins(): List<String> {
        val data = readSealed(dir.resolve(PINS), pinsData()) ?: return emptyList()
        return runCatching {
            DataInputStream(ByteArrayInputStream(data)).use { d ->
                check(d.readInt() == RECORD_FORMAT)
                List(d.readInt()) { d.readUTF() }
            }
        }.getOrElse { emptyList() }
    }

    fun savePins(pins: Collection<String>) {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { d ->
            d.writeInt(RECORD_FORMAT)
            d.writeInt(pins.size)
            for (path in pins) d.writeUTF(path)
        }
        writeSealed(dir.resolve(PINS), pinsData(), out.toByteArray())
    }

    private fun writeSealed(file: Path, aad: ByteArray, plain: ByteArray) {
        val nonce = ByteArray(NONCE).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, encryptionKey, GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        val sealed = cipher.doFinal(plain)
        val temp = file.resolveSibling("${file.fileName}.part")
        Files.write(temp, ByteBuffer.allocate(1 + NONCE + sealed.size).put(FORMAT).put(nonce).put(sealed).array())
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun readSealed(file: Path, aad: ByteArray): ByteArray? {
        if (!file.isRegularFile()) return null
        return runCatching {
            val blob = Files.readAllBytes(file)
            check(blob.size > 1 + NONCE + TAG && blob[0] == FORMAT)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, encryptionKey, GCMParameterSpec(128, blob, 1, NONCE))
            cipher.updateAAD(aad)
            cipher.doFinal(blob, 1 + NONCE, blob.size - 1 - NONCE)
        }.getOrNull()
    }

    companion object {
        /** The cache's chunk: the kernel writes 128 KiB at a time, so a chunk is re-sealed at most once per 1 MiB. */
        const val CHUNK = LinuxDriveCache.CHUNK
        private const val NONCE = 12
        private const val TAG = 16
        private const val FORMAT: Byte = 1
        private const val RECORD_FORMAT = 1
        private const val RECORD = "record"
        private const val SERVED = "served"

        /** The pins (F4): their paths name realm files, so they are sealed like everything else here. */
        const val PINS = "pins"
        private val KEPT_FILES = setOf(SERVED, PINS)
        private val ID_SHAPE = Regex("[0-9a-f]{32}")

        private fun chunkCount(size: Long) = ((size + CHUNK - 1) / CHUNK).toInt()

        private fun chunkData(id: String, index: Int) = "tenshu-drive-staging/1\n$id\n$index".encodeToByteArray()
        private fun recordData(id: String) = "tenshu-drive-staging/1\n$id\nrecord".encodeToByteArray()
        private fun servedData() = "tenshu-drive-staging/1\nserved".encodeToByteArray()
        private fun pinsData() = "tenshu-drive-staging/1\npins".encodeToByteArray()

        private fun derive(key: ByteArray, label: String): ByteArray =
            Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(label.encodeToByteArray())

        private fun createPrivateDirectory(path: Path) {
            if (path.isDirectory()) return
            runCatching {
                Files.createDirectories(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
            }.getOrElse { Files.createDirectories(path) }
        }

        private fun deleteTree(path: Path) {
            if (!Files.exists(path)) return
            runCatching { Files.walk(path).use { it.sorted(Comparator.reverseOrder()).toList() }.forEach { Files.deleteIfExists(it) } }
        }
    }
}
