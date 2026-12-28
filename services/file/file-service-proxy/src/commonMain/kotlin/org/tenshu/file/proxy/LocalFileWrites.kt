package org.tenshu.file.proxy

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.util.IncrementalSha256
import org.tenshu.core.common.util.toHexLower

/**
 * Who may touch the bytes at one path right now.
 *
 * ⚠⚠ An upload writes its bytes first, then the row that names them, then the journal entry that owes them to the relay.
 * Until the last of these, the new bytes look like a copy that has nothing to do with its row, and they are the only one.
 * [ReplacedCopies] and a finished download replace exactly such copies, so neither does while a write holds the path.
 * The journal entry protects them from there on, and the mark goes ([Write.isOwed]): one that outlived a long upload would
 * keep the copy for good.
 *
 * ⚠⚠ A write that was cut off, by a crash or by a cancel, leaves its path marked on the disk: the user's edit may be there
 * and nowhere else. The next write of the path that gets through takes the mark away. On iOS, where several processes share
 * the files, the mark is also how one knows of another's write. ⚠ The mark says what was at the path before: cut off ahead
 * of its first byte, a write changed nothing, and a mark that counted all the same would keep every later version out.
 *
 * ⚠⚠ On a Mac or a Windows PC a write can go into a file of another name ([FileDatabase.storedPath]), so it marks both.
 */
internal object LocalFileWrites {

    private data class Key(val fileDatabase: FileDatabase, val path: String)

    private class Slot {
        val mutex = Mutex()
        var users = 0
    }

    private data class State(val size: Long, val modifiedAtMs: Long?)

    private val slots = mutableMapOf<Key, Slot>()
    private val slotsLock = Mutex()

    /** The bytes one [writing] call puts at its path. */
    class Write internal constructor(private val fileDatabase: FileDatabase, private val path: String) {
        private var marked = emptyList<String>()
        private var wasUnfinished = false
        private var before: State? = null

        /** To be called right before the bytes are written. */
        fun begins() {
            wasUnfinished = isUnfinished(fileDatabase, path)
            before = fileDatabase.stateOf(path)
            marked = fileDatabase.namesOf(path)
            // ⚠⚠ What an earlier write left is the edit itself: unchanged, it has to stay protected.
            val text = before?.takeIf { !wasUnfinished && it.modifiedAtMs != null }?.let { "$OVER${it.size} ${it.modifiedAtMs}" } ?: EDIT
            marked.forEach { fileDatabase.writeRawByteArray(markOf(it), text.encodeToByteArray()) }
        }

        /** To be called once a row names the bytes and the journal owes them to the relay. */
        fun isOwed() {
            marked.forEach { fileDatabase.deleteFile(markOf(it)) }
            marked = emptyList()
        }

        internal fun failed() {
            // ⚠⚠ The mark of an earlier write that was cut off stays: its bytes are still the ones there.
            if (marked.isEmpty() || wasUnfinished) return
            val now = fileDatabase.stateOf(path)
            // ⚠ Without a time the bytes cannot be told from the old ones.
            if (now == before && (now == null || now.modifiedAtMs != null)) runCatching { isOwed() }
        }
    }

    /** Runs [block] as the one writer of [path]. ⚠ Not reentrant. */
    suspend fun <T> writing(fileDatabase: FileDatabase, path: String, block: suspend (Write) -> T): T =
        withSlot(keyOf(fileDatabase, path)) { slot ->
            slot.mutex.withLock {
                val write = Write(fileDatabase, path)
                try {
                    block(write).also { write.isOwed() }
                } catch (e: Throwable) {
                    write.failed()
                    throw e
                }
            }
        }

    /** Protects the bytes at [path] as an edit that may have been cut off, for as long as the row names [contentId]. */
    fun suspect(fileDatabase: FileDatabase, path: String, contentId: String) {
        if (!isMarked(fileDatabase, path)) fileDatabase.writeRawByteArray(markOf(path), "$SUSPECTED$contentId".encodeToByteArray())
    }

    /**
     * Whether a write of [path] is running somewhere or was cut off, so that its bytes may be nowhere else. [contentId] is the
     * one the row names now: a later version than that of a suspicion would have won over the edit as well, and ends it.
     */
    fun isUnfinished(fileDatabase: FileDatabase, path: String, contentId: String? = null): Boolean =
        fileDatabase.namesOf(path).any { name ->
            val text = fileDatabase.readBytes(markOf(name))?.get()?.decodeToString() ?: return@any false
            when {
                text.startsWith(OVER) -> fileDatabase.stateOf(path)?.let { "$OVER${it.size} ${it.modifiedAtMs}" != text } ?: true
                text.startsWith(SUSPECTED) -> contentId == null || text == "$SUSPECTED$contentId"
                else -> true
            }
        }

    /** Whether there is any mark, whatever it still says. */
    fun isMarked(fileDatabase: FileDatabase, path: String): Boolean = fileDatabase.namesOf(path).any { fileDatabase.fileSize(markOf(it)) != null }

    /** Other content is at [path] now, so there is nothing left to protect. */
    fun forget(fileDatabase: FileDatabase, path: String) = fileDatabase.namesOf(path).forEach { fileDatabase.deleteFile(markOf(it)) }

    /** The bytes moved from [fromPath] to [toPath], and what is known of them moves along. */
    fun moved(fileDatabase: FileDatabase, fromPath: String, toPath: String) {
        if (fileDatabase.fileSize(markOf(fromPath)) != null) fileDatabase.moveFile(markOf(fromPath), markOf(toPath)) else forget(fileDatabase, toPath)
    }

    private fun FileDatabase.stateOf(path: String): State? = fileSize(path)?.let { State(it, lastModifiedMs(path)) }

    /** [path], and the other name its bytes are stored under, if there is one. */
    private fun FileDatabase.namesOf(path: String): List<String> = listOfNotNull(path, storedPath(path)?.takeIf { it != path })

    /** ⚠ Without case: two such names can be one file, and where they are not, one only waits for the other. */
    private fun keyOf(fileDatabase: FileDatabase, path: String) = Key(fileDatabase, path.lowercase())

    /** What a mark says: an edit is there; one is, unless the file still has this size and time; it may be one. */
    private const val EDIT = "edit"
    private const val OVER = "over "
    private const val SUSPECTED = "suspected "

    /** ⚠ A hash: a file name can be as long as the disk allows, and then no longer name is left for its mark. */
    private fun markOf(path: String) =
        "/$COPY_CHECKS_FOLDER/writing/" + IncrementalSha256().apply { update(path.encodeToByteArray()) }.digest().toHexLower()

    /** Runs [block] with no writer of [path] beside it, or answers `null` at once when there is one. */
    suspend fun <T : Any> ifIdle(fileDatabase: FileDatabase, path: String, block: suspend () -> T): T? =
        withSlot(keyOf(fileDatabase, path)) { slot ->
            if (!slot.mutex.tryLock()) return@withSlot null
            try {
                block()
            } finally {
                slot.mutex.unlock()
            }
        }

    private suspend fun <T> withSlot(key: Key, block: suspend (Slot) -> T): T {
        val slot = slotsLock.withLock { slots.getOrPut(key) { Slot() }.also { it.users++ } }
        try {
            return block(slot)
        } finally {
            withContext(NonCancellable) { slotsLock.withLock { if (--slot.users == 0) slots.remove(key) } }
        }
    }
}
