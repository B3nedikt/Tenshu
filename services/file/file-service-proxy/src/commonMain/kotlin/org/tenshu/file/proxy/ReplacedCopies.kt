package org.tenshu.file.proxy

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.tenshu.core.Data
import org.tenshu.core.number.TInteger
import org.tenshu.core.time.UnixInstant
import org.tenshu.core.time.clock
import org.tenshu.core.TString
import org.tenshu.core.common.proxy.DataObserver
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.util.FileContentChunkSizeBytes
import org.tenshu.core.common.util.IncrementalSha256
import org.tenshu.core.common.util.bestEffort
import org.tenshu.core.common.util.toHexLower
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.ContentHash
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.File
import org.tenshu.core.file.LastModifiedAt
import org.tenshu.core.file.Size
import org.tenshu.core.file.sync.SyncPolicy
import org.tenshu.core.file.system.hasDotSegment
import org.tenshu.core.schema.propertyRef
import org.tenshu.sync.common.ContentResolvability
import org.tenshu.sync.common.SyncBlockEmitterHolder

/**
 * Gives up this device's copy of a file once another device has replaced the file's content and the new one can be had.
 *
 * A personal file's bytes live at its path, and every reader takes what is there without asking which content it is. A
 * peer's overwrite changes the row and nothing at the path, so the old version would be served for good. Once the copy is
 * gone, the ordinary on-demand read fetches the new one.
 *
 * ⚠⚠ **It deletes a user's bytes, so a copy goes only when all of this holds:** the row names another content than the
 * copy's hash says, **the relay has that content** (a row is sent at once and its content when there is Wi-Fi, days later
 * or never, and until then the old copy may be the last one anywhere), no queued upload reads from the path, no write of
 * the path is running or was cut off ([LocalFileWrites]), the bytes are not another file's that the disk takes for this
 * one, and they were not written moments ago ([settleMs]). Anything else keeps it and asks again later.
 *
 * ⚠⚠ What is kept offline is never deleted here. It is [Outcome.stale], and the offline keeper fetches the new content
 * over it, so there is a readable version at every moment.
 *
 * ⚠ What is left to check is kept in a file, because a copy that missed its one check would stay for good. What an older
 * version left behind is found by [sweep]. ⚠⚠ That version marked no write, so a copy nobody noted whose bytes are younger
 * than its row may be an edit it was cut off in: it stays until the row names yet another content. ⚠ A noted one needs no such
 * care: ingest drops a row it already has, so a note says that the row came after the copy.
 */
internal class ReplacedCopies(
    private val sessionContext: SessionContext,
    private val fileDatabase: FileDatabase,
    private val emitterHolder: SyncBlockEmitterHolder,
    /** Whose offline rules apply, or `null` on a runtime that keeps nothing offline. */
    private val deviceId: () -> String? = { null },
    private val settleMs: Long = SETTLE_MS,
) {
    private val pending = PendingCopyChecks(sessionContext, fileDatabase)

    /** [stale] copies are kept offline and wait for the keeper; [waiting] when another one is worth a later look. */
    class Outcome(
        val dropped: List<String>,
        val stale: Set<String>,
        val waiting: Boolean,
        /** There was more to read than one look may, and the rest was not looked at. */
        val isPartial: Boolean = false,
    )

    private class Checked(val row: Row, val copy: Copy, val isCurrent: Boolean)

    /** What the hash of a copy last said. ⚠ An edit of a row's other fields arrives like any other, and a wait can be long. */
    private val checked = mutableMapOf<String, Checked>()

    private var hashedBytes = 0L

    /** Notes [path] for [drain] when there is a copy to check, and says whether there is. */
    fun record(path: String): Boolean {
        if (hasDotSegment(path) || fileDatabase.fileSize(path) == null) return false
        pending.add(path)
        return true
    }

    suspend fun drain(budgetBytes: Long = SWEEP_BUDGET_BYTES): Outcome = draining.withLock { drainHeld(Pass(), budgetBytes) }

    private suspend fun drainHeld(pass: Pass, budgetBytes: Long): Outcome {
        val dropped = mutableListOf<String>()
        val stale = mutableSetOf<String>()
        var waiting = false
        var isPartial = false
        hashedBytes = 0L
        val isThrough = pending.process { path ->
            // ⚠ After a store was rebuilt every copy is noted, and a phone must not read them all in one go.
            if (hashedBytes >= budgetBytes) return@process false.also { isPartial = true }
            when (pass.check(path)) {
                Verdict.CURRENT -> true
                Verdict.DROPPED -> true.also { dropped += path }
                Verdict.STALE -> false.also { stale += path }
                Verdict.IN_USE -> false.also { waiting = true }
            }
        }
        return Outcome(dropped, stale, waiting, isPartial || !isThrough)
    }

    /**
     * Everything noted, then the copies among [paths] whose size is not their row's, then every copy's hash once per
     * device, at most [budgetBytes] per call: an older version of this app left outdated copies and no note of them.
     * Answers with the [Outcome.stale] ones.
     */
    suspend fun sweep(paths: List<String>, budgetBytes: Long = SWEEP_BUDGET_BYTES): Set<String> = draining.withLock {
        val pass = Pass()
        val stale = drainHeld(pass, budgetBytes).stale.toMutableSet()
        sweepHeld(pass, paths, budgetBytes, stale)
        stale
    }

    /** Whether the one-time look at every copy is done. */
    fun isSwept(): Boolean = fileDatabase.readBytes(CHECKED_TO)?.get()?.decodeToString() == ALL_CHECKED

    /**
     * Whether every copy here is known to be of its row's version. ⚠ One that is in use, cannot be read, or was not
     * looked at yet is not known to be.
     */
    suspend fun areAllCurrent(budgetBytes: Long = SWEEP_BUDGET_BYTES): Boolean {
        val rest = drain(budgetBytes)
        return rest.stale.isEmpty() && !rest.waiting && !rest.isPartial && isSwept()
    }

    private suspend fun sweepHeld(pass: Pass, paths: List<String>, budgetBytes: Long, stale: MutableSet<String>) {
        suspend fun checkOrNote(path: String) {
            if (path in stale) return
            val verdict = pass.check(path)
            if (verdict == Verdict.STALE) stale += path
            if (verdict == Verdict.STALE || verdict == Verdict.IN_USE) pending.add(path)
        }
        val checkedTo = fileDatabase.readBytes(CHECKED_TO)?.get()?.decodeToString()
        pass.mayBeCutOff = checkedTo != ALL_CHECKED
        // ⚠ What is still noted was looked at just now, and a note says that the row came after the copy.
        val noted = pending.noted()
        val held = paths.filter { it !in noted && !hasDotSegment(it) && fileDatabase.fileSize(it) != null }
        for (path in held) {
            val recorded = rowAt(path)?.size ?: continue
            if (recorded != fileDatabase.fileSize(path)) checkOrNote(path)
        }
        if (checkedTo == ALL_CHECKED) return
        var left = budgetBytes
        var reached = ALL_CHECKED
        var last = checkedTo
        for (path in held.sorted()) {
            if (checkedTo != null && path <= checkedTo) continue
            if (left <= 0L) {
                reached = last ?: return
                break
            }
            left -= fileDatabase.fileSize(path) ?: 0L
            checkOrNote(path)
            last = path
        }
        fileDatabase.writeRawByteArray(CHECKED_TO, reached.encodeToByteArray())
    }

    private enum class Verdict { CURRENT, DROPPED, STALE, IN_USE }

    /** One look at any number of copies: the offline rules are read once, and a relay out of reach is asked once. */
    private inner class Pass {
        private val rules = deviceId()?.let { sessionContext.readFileSyncRuleSet(it) }
        private var relayAnswers = true

        /** Whether a copy younger than its row is taken for an edit an older version of this app was cut off in. */
        var mayBeCutOff = false

        /** ⚠ One copy that cannot be read, on a damaged disk for example, must not keep all others from being looked at. */
        suspend fun check(path: String): Verdict = try {
            verdictOn(path)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            println("ReplacedCopies -> a copy could not be checked: ${e::class.simpleName}")
            Verdict.IN_USE
        }

        private suspend fun verdictOn(path: String): Verdict {
            val row = rowAt(path) ?: return Verdict.CURRENT
            val copy = copyAt(path) ?: return Verdict.CURRENT
            // A row with no content id has nothing to fetch instead.
            val contentId = row.contentId ?: return Verdict.CURRENT
            // ⚠ A copy that cannot be read says nothing about which content it is.
            if (isCurrent(path, row, copy) ?: return Verdict.IN_USE) {
                if (row.contentHash != null && LocalFileWrites.isMarked(fileDatabase, path)) {
                    LocalFileWrites.ifIdle(fileDatabase, path) {
                        if (rowAt(path) == row && copyAt(path) == copy) LocalFileWrites.forget(fileDatabase, path)
                    }
                }
                return Verdict.CURRENT
            }
            // Another file's bytes: there is no copy of this one.
            if (sessionContext.isAnotherFilesCopy(fileDatabase, path)) return Verdict.CURRENT
            if (mayBeCutOff && (copy.modifiedAtMs ?: Long.MAX_VALUE) > (row.writtenAtMs ?: Long.MIN_VALUE)) {
                LocalFileWrites.suspect(fileDatabase, path, contentId)
            }
            if (isNeeded(path, copy, contentId)) return Verdict.IN_USE
            if (rules?.effectivePolicy(path) == SyncPolicy.KEEP_OFFLINE) return Verdict.STALE
            if (!relayHas(path, contentId)) return Verdict.IN_USE
            return LocalFileWrites.ifIdle(fileDatabase, path) {
                // ⚠ Again: hash and relay took a while, and the verdict is about the row and the bytes it read.
                if (isNeeded(path, copy, contentId)) return@ifIdle Verdict.IN_USE
                sessionContext.database.transaction {
                    if (rowAt(path) == row && copyAt(path) == copy) fileDatabase.deleteFile(path)
                }
                // ⚠ Windows does not delete a file that somebody is reading, and does not say so either.
                if (fileDatabase.fileSize(path) == null) Verdict.DROPPED else Verdict.IN_USE
            } ?: Verdict.IN_USE
        }

        private suspend fun relayHas(path: String, contentId: String): Boolean {
            if (!relayAnswers) return false
            val answer = emitterHolder.fileContentEmitter?.contentResolvability(idOf(path), contentId)
            if (answer == null || answer == ContentResolvability.UNKNOWN) relayAnswers = false
            return answer == ContentResolvability.RESOLVABLE
        }
    }

    private suspend fun isNeeded(path: String, copy: Copy, contentId: String): Boolean {
        val now = sessionContext.context.clock().nowEpochMillis()
        return copy.modifiedAtMs != null && now - copy.modifiedAtMs in 0 until settleMs ||
            LocalFileWrites.isUnfinished(fileDatabase, path, contentId) || isOwed(path)
    }

    /** ⚠ No emitter yet reads as owed: whoever cannot see the journal must not delete what it may still need. */
    private suspend fun isOwed(path: String): Boolean =
        emitterHolder.fileContentEmitter?.hasQueuedContentAt(path) ?: true

    /** `null` when the copy cannot be read. */
    private suspend fun isCurrent(path: String, row: Row, copy: Copy): Boolean? {
        checked[path]?.let { if (it.row == row && it.copy == copy) return it.isCurrent }
        val isCurrent = if (row.contentHash == null) {
            row.size == null || row.size == copy.size
        } else {
            hashedBytes += copy.size
            (hashAt(path, copy.size) ?: return null) == row.contentHash
        }
        if (checked.size >= MAX_REMEMBERED) checked.clear()
        checked[path] = Checked(row, copy, isCurrent)
        return isCurrent
    }

    /** The whole-file hash of the copy, one chunk in memory at a time; `null` when it cannot be read. */
    private suspend fun hashAt(path: String, size: Long): String? {
        val hasher = IncrementalSha256()
        var offset = 0L
        do {
            val length = minOf(FileContentChunkSizeBytes.toLong(), size - offset).toInt()
            val chunk = if (length == 0) ByteArray(0) else fileDatabase.readBytesRange(path, offset, length) ?: return null
            if (chunk.size != length) return null
            hasher.update(chunk)
            offset += length
            yield()
        } while (offset < size)
        return hasher.digest().toHexLower()
    }

    private data class Row(val contentId: String?, val contentHash: String?, val size: Long?, val writtenAtMs: Long?)

    private data class Copy(val size: Long, val modifiedAtMs: Long?)

    private fun copyAt(path: String): Copy? =
        fileDatabase.fileSize(path)?.let { Copy(it, fileDatabase.lastModifiedMs(path)) }

    private fun idOf(path: String) =
        DataId.StringDataId.create(context = sessionContext.context, type = File.ID, keyValue = path)

    private fun rowAt(path: String): Row? {
        val row = sessionContext.database.getData(idOf(path), asEntity = true) ?: return null
        fun text(propertyId: String) =
            (sessionContext.resolveProperty(row, propertyRef(propertyId)) as? TString)?.get()?.takeIf { it.isNotBlank() }
        return Row(
            contentId = text(File.ContentId.id),
            contentHash = text(File.ContentHash.id),
            size = (sessionContext.resolveProperty(row, propertyRef(File.Size.id)) as? TInteger)?.get(),
            writtenAtMs = (sessionContext.resolveProperty(row, propertyRef(File.LastModifiedAt.id)) as? UnixInstant)?.get(),
        )
    }

    companion object {
        /** A copy younger than this may be an upload another process has not journalled yet. */
        const val SETTLE_MS = 30_000L
        private const val MAX_REMEMBERED = 20_000
        private const val SWEEP_BUDGET_BYTES = 2L * 1024 * 1024 * 1024

        /** How far the one-time pass over all copies got: the last path checked, or [ALL_CHECKED]. */
        private const val CHECKED_TO = "/$COPY_CHECKS_FOLDER/checked-to"
        private const val ALL_CHECKED = "*"

        private val draining = Mutex()
    }
}

/**
 * Whether the bytes at [path] are those of a file with another name, which a Mac's or a Windows PC's disk takes for this one.
 * ⚠ The other name counts only while a file has it: after a folder was renamed from "docs" to "Docs" on another device, the
 * folder keeps its old name on this disk.
 */
internal fun SessionContext.isAnotherFilesCopy(fileDatabase: FileDatabase, path: String): Boolean {
    val stored = fileDatabase.storedPath(path) ?: return true
    return stored != path && database.getData(DataId.StringDataId.create(context = context, type = File.ID, keyValue = stored)) != null
}

/**
 * The paths whose copy still has to be checked, one per line in a file of this device.
 *
 * ⚠ Appended to, never rewritten, when a path is added: a device that was away for long can take in thousands of rows at
 * once, inside the store's transaction. Every access is in that transaction, which is what serialises them.
 */
internal class PendingCopyChecks(
    private val sessionContext: SessionContext,
    private val fileDatabase: FileDatabase,
    /** Where the lines are kept. [ConflictCopies] keeps its notes the same way, in a file of its own. */
    private val file: String = FILE,
) {
    fun add(path: String) = sessionContext.database.transaction {
        fileDatabase.writeBytesRange(file, fileDatabase.fileSize(file) ?: 0L, lineOf(path).encodeToByteArray())
    }

    fun noted(): Set<String> = sessionContext.database.transaction { pathsIn(read()) }

    /** A copy follows its file to [toPath], and so does its check. */
    fun moved(fromPath: String, toPath: String) = sessionContext.database.transaction {
        if (fromPath in pathsIn(read())) add(toPath)
    }

    /**
     * Offers every path to [isDone] and forgets those it answers `true` for. What is added meanwhile stays. Answers `false`
     * when it stopped early. ⚠ It saves as it goes: the app can be ended at any time, and each copy costs a hash.
     */
    suspend fun process(isDone: suspend (path: String) -> Boolean): Boolean {
        var seen = sessionContext.database.transaction { read() }
        val ahead = ArrayDeque(pathsIn(seen))
        val kept = mutableListOf<String>()
        while (ahead.isNotEmpty()) {
            repeat(minOf(SAVE_EVERY, ahead.size)) {
                val path = ahead.removeFirst()
                if (!isDone(path)) kept += path
            }
            val rest = (kept + ahead).joinToString("") { lineOf(it) }.encodeToByteArray()
            val isSaved = sessionContext.database.transaction {
                val now = read()
                // ⚠ On iOS every app checks for itself: another may have rewritten the notes. Its list stands, and what was
                // done here is only looked at once more.
                if (now.size < seen.size || !now.copyOf(seen.size).contentEquals(seen)) return@transaction false
                val all = rest + now.copyOfRange(seen.size, now.size)
                // ⚠ On a full disk the notes stay as they are, and what was done is only looked at once more.
                runCatching { if (all.isEmpty()) fileDatabase.deleteFile(file) else fileDatabase.writeRawByteArray(file, all) }.isSuccess
            }
            if (!isSaved) return false
            seen = rest
        }
        return true
    }

    private fun read(): ByteArray = fileDatabase.readBytes(file)?.get() ?: ByteArray(0)

    private fun pathsIn(bytes: ByteArray): Set<String> =
        bytes.decodeToString().split('\n').filter { it.isNotEmpty() }
            .mapTo(linkedSetOf()) { it.replace("%0A", "\n").replace("%25", "%") }

    private fun lineOf(path: String) = path.replace("%", "%25").replace("\n", "%0A") + "\n"

    private companion object {
        const val FILE = "/$COPY_CHECKS_FOLDER/pending"
        const val SAVE_EVERY = 200
    }
}

/**
 * Notes a file whose row came from another device, and checks its copy on [scope] until that is settled.
 *
 * ⚠ It cannot tell what changed, because an observer sees only the new row. A hash of the copy is what decides, and only a
 * file this device holds is read.
 */
internal class ReplacedCopyObserver(
    private val sessionContext: SessionContext,
    private val copies: ReplacedCopies,
    scope: CoroutineScope,
    /** Fetches what is kept offline on this device, over copies another device replaced. */
    private val fetchKeptOffline: suspend () -> Unit,
    /** Every file's path, on a runtime without an offline keeper, whose rounds do the one-time look at every copy elsewhere. */
    private val allPaths: (() -> List<String>)? = null,
) : DataObserver {

    private val wanted = Channel<Unit>(Channel.CONFLATED)

    /** Kept-offline copies the keeper was already asked to replace. ⚠ It walks all files, and rows arrive by the hundred. */
    private var fetched = emptySet<String>()

    /** ⚠ Content that is damaged at the relay is downloaded whole each time, so the rest is left to the keeper's own rounds. */
    private var fetches = 0

    private var isPartial = false

    init {
        scope.launch {
            allPaths?.let { paths ->
                bestEffort("ReplacedCopies -> looking at every copy once") { if (!copies.isSwept()) copies.sweep(paths()) }
            }
            var nextLookMs: Long? = null
            while (true) {
                val asked = nextLookMs?.let { withTimeoutOrNull(it) { wanted.receive() } != null } ?: true.also { wanted.receive() }
                val before = nextLookMs
                nextLookMs = when {
                    settled(askAgain = !asked) -> null
                    asked || before == null || isPartial -> ReplacedCopies.SETTLE_MS
                    // ⚠ The content of a row can be days away.
                    else -> (before * 2).coerceAtMost(MAX_WAIT_MS)
                }
            }
        }
    }

    private suspend fun settled(askAgain: Boolean): Boolean = try {
        val outcome = copies.drain()
        isPartial = outcome.isPartial
        val isNew = !fetched.containsAll(outcome.stale)
        if (isNew) fetches = 0
        val fetch = outcome.stale.isNotEmpty() && (isNew || askAgain && fetches < MAX_FETCHES)
        fetched = outcome.stale
        if (fetch) {
            fetches++
            fetchKeptOffline()
        }
        outcome.stale.isEmpty() && !outcome.waiting && !outcome.isPartial
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        // The notes are kept.
        println("ReplacedCopies -> check failed: ${e::class.simpleName}")
        false
    }

    override fun onDataSaved(data: Data, origin: WriteOrigin) {
        if (origin != WriteOrigin.SYNC_INGEST) return
        // ⚠ Runs inside ingest's observer fanout, where a throw takes down the whole tick.
        runCatching {
            val id = sessionContext.getDataId(data) as? DataId.StringDataId ?: return
            if (id.type.get() != File.ID) return
            if (copies.record(id.keyValue.get())) check()
        }
    }

    override fun onDataDeleted(dataId: DataId, origin: WriteOrigin) = Unit

    /** Has what is noted checked soon, and once, however often it is asked. */
    fun check() {
        wanted.trySend(Unit)
    }

    private companion object {
        const val MAX_WAIT_MS = 3_600_000L
        const val MAX_FETCHES = 8
    }
}

/** What [initFileService] needs to give up replaced copies: the journal of unsent uploads, and whose offline rules apply. */
class ReplacedCopiesWiring(
    val emitterHolder: SyncBlockEmitterHolder,
    /** Whether an offline keeper runs here and looks at every copy. */
    val hasKeeper: Boolean = true,
    /** This device's id, or `null` on a runtime that keeps nothing offline. */
    val deviceId: () -> String? = { null },
)
