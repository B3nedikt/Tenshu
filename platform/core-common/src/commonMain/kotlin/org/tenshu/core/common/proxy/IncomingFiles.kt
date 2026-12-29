package org.tenshu.core.common.proxy

/**
 * Where a file is written before it has its place in a [FileDatabase]: an upload streams into a
 * file here and then [moveInto]s the store, so a path in the store never holds half a file
 * (`file-streaming-upload.md` D2).
 *
 * ⚠⚠ Not part of the store's namespace: no [FileDatabase] path reaches a file here, whatever a
 * user names theirs, so everything in it belongs to a write in progress and may be cleaned up
 * without looking at a row. It sits on the store's volume, so [moveInto] is a rename.
 *
 * A [name] is the writer's own, unique per write (an id it generated): letters, digits, `-` and
 * `_` only.
 */
interface IncomingFiles {

    /** Writes [bytes] at [offset] of the file [name], creating it; a positional write. */
    fun writeRange(name: String, offset: Long, bytes: ByteArray)

    /** The length of [name], or `null` when there is no such file. */
    fun size(name: String): Long?

    /**
     * Up to [length] bytes of [name] from [offset], fewer only where the file ends, or `null`
     * when there is no such file. A positional read: none of the rest is held.
     */
    fun readRange(name: String, offset: Long, length: Int): ByteArray?

    /**
     * Gives [name] its place: it becomes the file at [toPath] in the store, replacing what is
     * there, with [FileDatabase.moveFile]'s rules for the destination. `false` when there is no
     * [name] to move, and then nothing at [toPath] has changed.
     */
    fun moveInto(name: String, toPath: String): Boolean

    /**
     * The bytes a write here may still take, or `null` when the volume does not say. For a writer
     * that knows its size to refuse before it starts instead of filling the disk half-way.
     */
    fun availableSpaceBytes(): Long? = null

    /** Removes [name] if it is still here. A writer that fails calls this for its own file. */
    fun delete(name: String)

    /**
     * Removes every file last written before [epochMs]: what a crashed write left behind.
     * ⚠ By age, never all of them: on iPhone several processes write here at once.
     */
    fun deleteWrittenBefore(epochMs: Long)

    companion object {
        /** @throws IllegalArgumentException for a [name] that could address anything but a file here. */
        fun requireName(name: String) {
            require(name.isNotEmpty() && name.all { it.isLetterOrDigit() && it.code < 128 || it == '-' || it == '_' }) {
                "not an incoming file name: '$name'"
            }
        }
    }
}

/**
 * [IncomingFiles] held in memory, for a store that is ([InMemoryFileDatabase], a test's own).
 * [place] puts a finished file into the store. ⚠ It has no clock of its own: a file is stamped
 * with [now] when written, which a test sets.
 */
class InMemoryIncomingFiles(private val place: (toPath: String, bytes: ByteArray) -> Unit) : IncomingFiles {
    private val files = mutableMapOf<String, ByteArray>()
    private val writtenAt = mutableMapOf<String, Long>()

    var now: () -> Long = { 0L }

    /** The names here now. */
    val names: Set<String> get() = files.keys.toSet()

    override fun writeRange(name: String, offset: Long, bytes: ByteArray) {
        IncomingFiles.requireName(name)
        val existing = files[name] ?: ByteArray(0)
        val end = (offset + bytes.size).toInt()
        val target = if (end > existing.size) existing.copyOf(end) else existing
        bytes.copyInto(target, destinationOffset = offset.toInt())
        files[name] = target
        writtenAt[name] = now()
    }

    override fun size(name: String): Long? = files[name]?.size?.toLong()

    override fun readRange(name: String, offset: Long, length: Int): ByteArray? {
        val bytes = files[name] ?: return null
        val from = offset.coerceIn(0L, bytes.size.toLong()).toInt()
        return bytes.copyOfRange(from, minOf(bytes.size.toLong(), from.toLong() + length).toInt())
    }

    override fun moveInto(name: String, toPath: String): Boolean {
        val bytes = files[name] ?: return false
        place(toPath, bytes)
        delete(name)
        return true
    }

    override fun delete(name: String) {
        files.remove(name)
        writtenAt.remove(name)
    }

    override fun deleteWrittenBefore(epochMs: Long) {
        writtenAt.filterValues { it < epochMs }.keys.toList().forEach(::delete)
    }
}
