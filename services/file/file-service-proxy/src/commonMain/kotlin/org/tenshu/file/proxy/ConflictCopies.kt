package org.tenshu.file.proxy

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.LostWriteObserver
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.util.HlcStamp
import org.tenshu.core.common.util.IncrementalSha256
import org.tenshu.core.common.util.toHexLower
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.ContentHash
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.ContentModifiedAt
import org.tenshu.core.file.CreatedAt
import org.tenshu.core.file.File
import org.tenshu.core.file.Folder
import org.tenshu.core.file.LastModifiedAt
import org.tenshu.core.file.Size
import org.tenshu.core.number.TInteger
import org.tenshu.core.schema.propertyRef
import org.tenshu.core.time.UnixInstant
import org.tenshu.core.time.clock
import org.tenshu.sync.common.ContentResolvability
import org.tenshu.sync.common.SyncBlockEmitterHolder

/**
 * Keeps the version of a file that lost against an edit made here, as `name (conflict, <device>).ext` beside it.
 *
 * Two devices that change one file without knowing of each other both send their row, and the later one stays
 * everywhere. The other version would be gone: its row is replaced, and the device that made it gives its bytes up as
 * an outdated copy ([ReplacedCopies]).
 *
 * ⚠⚠ **Only the device whose edit stays can tell**, and it does not hold the other version's bytes. So it notes the
 * version ([note]) and saves a row that names its content ([drain]). No bytes are copied. The device that made the
 * lost version sends its content as it would have anyway: a queued upload goes out for as long as the bytes at its
 * path are the ones it was queued for, whatever the row names by then.
 *
 * ⚠⚠ **At once, and not when the relay has the content.** The relay frees content no row names, minutes after its last
 * holder went, uploaded or not, and the lost version's only holder went when the edit that stays reached the relay.
 * The copy's row is what holds it from then on. Until its device has sent the content the copy is a file that cannot
 * be opened yet, like any file whose device is away from Wi-Fi. One that never arrives is removed after [keepMs]:
 * its device was lost or reset.
 *
 * ⚠⚠ **One copy for a device, of its last version.** Every save is a block of its own, and each one made while this
 * device was away loses here in the same way: a device that saved a file fifty times would leave fifty copies, all but
 * one of versions it replaced itself. The copy of a device's version is the same row for as long as nobody touched it,
 * and a later version of that device replaces what it names.
 *
 * ⚠ Not noted: a version that has the same content as the one that stays, and the versions this device's own edits
 * replaced ([replaced]): those lost against an edit made in knowledge of them, and arrive again when the other
 * device only changed something else about the row.
 */
internal class ConflictCopies(
    private val sessionContext: SessionContext,
    private val fileDatabase: FileDatabase,
    private val emitterHolder: SyncBlockEmitterHolder,
    private val keepMs: Long = KEEP_MS,
) {
    private val notes = PendingCopyChecks(sessionContext, fileDatabase, NOTES)

    private class Version(val contentId: String?, val contentHash: String?, val size: Long?, val times: Map<String, Long>)

    private class Note(
        val path: String,
        val contentId: String,
        val contentHash: String?,
        val size: Long?,
        val times: Map<String, Long>,
        val writtenAt: HlcStamp,
        val notedAtMs: Long,
    ) {
        val deviceId: String get() = writtenAt.deviceId
    }

    /** The copy that was added for [deviceId]'s version of [path], which names [contentId]. */
    private class Added(
        val path: String,
        val copyPath: String,
        val contentId: String,
        val writtenAt: HlcStamp,
        val addedAtMs: Long,
    ) {
        val deviceId: String get() = writtenAt.deviceId
    }

    /**
     * Notes [lost], which another device wrote and which lost against this device's [kept], and says whether it did.
     * ⚠⚠ Called inside ingest's transaction.
     */
    fun note(kept: Data, lost: Data, lostAt: HlcStamp): Boolean {
        val id = sessionContext.getDataId(lost) as? DataId.StringDataId ?: return false
        if (id.type.get() != File.ID) return false
        val path = id.keyValue.get()
        val theirs = versionOf(lost)
        // A folder has none, and so has a file of a version of this app that knew no content ids.
        val contentId = theirs.contentId ?: return false
        val ours = versionOf(sessionContext.database.getData(id, asEntity = true) ?: kept)
        if (contentId == ours.contentId) return false
        if (theirs.contentHash != null && theirs.contentHash == ours.contentHash) return false
        if (contentId in replacedAt(fileDatabase, path)) return false
        val now = sessionContext.context.clock().nowEpochMillis()
        // ⚠ A device id is a line of this file's as little as a path is: without what separates the fields.
        val writtenAt = lostAt.copy(deviceId = lostAt.deviceId.filter { !it.isISOControl() })
        notes.add(lineOf(Note(path, contentId, theirs.contentHash, theirs.size, theirs.times, writtenAt, now)))
        return true
    }

    /**
     * Adds the copy of every noted version, removes those whose content never came, and says whether it got through.
     */
    suspend fun drain(): Boolean = draining.withLock {
        // ⚠ Each note by itself, in whatever order: [add] goes by when a version was written, never by when it came.
        val isThrough = notes.process { line -> noteOf(line)?.let { isAdded(it) } ?: true }
        removeWhatNeverCame() && isThrough
    }

    private suspend fun isAdded(note: Note): Boolean = try {
        when {
            // The folder went, and its files with it.
            !isFolder(rowAt(note.path.substringBeforeLast('/').ifEmpty { "/" })) -> Unit
            // A later edit made it the file's version after all.
            versionOf(rowAt(note.path)).contentId == note.contentId -> Unit
            else -> add(note)
        }
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        println("ConflictCopies -> a copy could not be added: ${e::class.simpleName}")
        false
    }

    private fun add(note: Note) {
        val before = added().firstOrNull { it.path == note.path && it.deviceId == note.deviceId }
        // An older version of its device, come late.
        if (before != null && before.writtenAt >= note.writtenAt) return
        val now = sessionContext.context.clock().nowEpochMillis()
        // ⚠ Only a copy nobody touched is this device's to change: renamed, edited or deleted, it is the user's.
        val untouched = before?.copyPath?.takeIf { versionOf(rowAt(it)).contentId == before.contentId }
        val copyPath = untouched ?: freeNameFor(note) ?: return
        // ⚠ As one: a copy that was saved and not remembered is never brought up to a later version, nor removed.
        sessionContext.database.transaction {
            save(copyPath, note)
            // ⚠ What was downloaded of the version it named until now would be read as the one it names from here on.
            if (untouched != null) fileDatabase.deleteFile(copyPath)
            remember(Added(note.path, copyPath, note.contentId, note.writtenAt, now), instead = before)
        }
    }

    /** `null` when a copy of this content is there already: a note can be looked at twice. */
    private fun freeNameFor(note: Note): String? {
        val folder = note.path.substringBeforeLast('/')
        val name = note.path.substringAfterLast('/')
        val device = deviceNameOf(note.deviceId)
        var n = 1
        while (true) {
            val target = "$folder/${conflictName(name, device, n++)}"
            val taken = rowAt(target)
            if (taken != null && versionOf(taken).contentId == note.contentId) return null
            if (taken == null && fileDatabase.fileSize(target) == null) return target
        }
    }

    private fun save(target: String, note: Note) {
        val entity = Entity.create<File>(
            context = sessionContext.context,
            composite = File.create(sessionContext.context, target),
        ) {
            set(File.ContentId, note.contentId)
            note.contentHash?.let { set(File.ContentHash, it) }
            note.size?.let { set(File.Size, it) }
            note.times[File.LastModifiedAt.id]?.let { set(File.LastModifiedAt, it) }
            note.times[File.CreatedAt.id]?.let { set(File.CreatedAt, it) }
            note.times[File.ContentModifiedAt.id]?.let { set(File.ContentModifiedAt, it) }
        }
        sessionContext.saveData(entity)
    }

    /**
     * A copy whose content the relay still does not have [keepMs] after it was added is removed, if it is still that
     * copy. ⚠ Asked once it is that old and not before: until then nothing is done with the answer.
     * `false` when the relay could not say, so that it is asked again.
     */
    private suspend fun removeWhatNeverCame(): Boolean {
        var isAnswered = true
        val now = sessionContext.context.clock().nowEpochMillis()
        for (copy in added().filter { now - it.addedAtMs > keepMs }) {
            val state = try {
                emitterHolder.fileContentEmitter?.contentResolvability(idOf(copy.copyPath), copy.contentId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                null
            }
            when (state) {
                ContentResolvability.RESOLVABLE -> forget(copy)
                ContentResolvability.ABSENT -> {
                    if (versionOf(rowAt(copy.copyPath)).contentId == copy.contentId) {
                        println("ConflictCopies -> a version never reached the relay, and its copy is removed")
                        sessionContext.deleteData(idOf(copy.copyPath))
                    }
                    forget(copy)
                }
                // Out of reach, or no relay here.
                else -> isAnswered = false
            }
        }
        return isAnswered
    }

    private fun added(): List<Added> =
        fileDatabase.readBytes(ADDED)?.get()?.decodeToString().orEmpty().split('\n').mapNotNull(::addedOf)

    private fun remember(copy: Added, instead: Added?) = rewrite { it.filterNot { other -> other.isOf(instead) } + copy }

    private fun forget(copy: Added) = rewrite { it.filterNot { other -> other.isOf(copy) } }

    private fun Added.isOf(other: Added?) = other != null && path == other.path && deviceId == other.deviceId

    private fun rewrite(change: (List<Added>) -> List<Added>) = sessionContext.database.transaction {
        val lines = change(added()).joinToString("") { lineOf(it) + "\n" }
        if (lines.isEmpty()) fileDatabase.deleteFile(ADDED) else fileDatabase.writeRawByteArray(ADDED, lines.encodeToByteArray())
    }

    private fun lineOf(copy: Added): String = listOf(
        copy.contentId, copy.deviceId, copy.writtenAt.physicalTime.toString(), copy.writtenAt.logicalCounter.toString(),
        copy.addedAtMs.toString(), escaped(copy.path), escaped(copy.copyPath),
    ).joinToString(SEPARATOR)

    private fun addedOf(line: String): Added? {
        val fields = line.split(SEPARATOR)
        if (fields.size != 7 || fields[0].isEmpty()) return null
        return Added(
            path = unescaped(fields[5]),
            copyPath = unescaped(fields[6]),
            contentId = fields[0],
            writtenAt = HlcStamp(fields[2].toLongOrNull() ?: return null, fields[3].toLongOrNull() ?: return null, fields[1]),
            addedAtMs = fields[4].toLongOrNull() ?: return null,
        )
    }

    /** A path can hold anything, and here two of them share a line. */
    private fun escaped(path: String) = path.replace("%", "%25").replace("\t", "%09").replace("\n", "%0A")

    private fun unescaped(path: String) = path.replace("%0A", "\n").replace("%09", "\t").replace("%25", "%")

    /** The name its device has in this realm; `null` when it is not known here. */
    private fun deviceNameOf(deviceId: String): String? {
        if (deviceId.isEmpty()) return null
        val id = DataId.StringDataId.create(context = sessionContext.context, type = DEVICE_TYPE, keyValue = deviceId)
        val row = sessionContext.database.getData(id) ?: return null
        return runCatching {
            if (row is Entity<*>) row.getFieldValue<String>(DEVICE_NAME) else (row as Composite).getField<TString>(DEVICE_NAME).get()
        }.getOrNull()
    }

    private fun isFolder(row: Data?): Boolean = row is Folder || (row as? Entity<*>)?.type?.get() == Folder.ID

    private fun idOf(path: String) =
        DataId.StringDataId.create(context = sessionContext.context, type = File.ID, keyValue = path)

    private fun rowAt(path: String): Data? = sessionContext.database.getData(idOf(path), asEntity = true)

    private fun versionOf(row: Data?): Version {
        if (row == null) return Version(null, null, null, emptyMap())
        // ⚠⚠ An entity carries its properties, and what it does not carry it does not have: resolved, a property a
        // row from a block lacks would be read from the row that is stored under the same id, which is this device's.
        val carried = (row as? Entity<*>)?.properties?.mapKeys { it.key.get() }
        fun value(propertyId: String): Data? =
            if (carried != null) carried[propertyId] else runCatching { sessionContext.resolveProperty(row, propertyRef(propertyId)) }.getOrNull()
        fun text(propertyId: String) = (value(propertyId) as? TString)?.get()?.takeIf { it.isNotBlank() }
        val times = TIMES.mapNotNull { id -> (value(id) as? UnixInstant)?.get()?.let { id to it } }.toMap()
        return Version(text(File.ContentId.id), text(File.ContentHash.id), (value(File.Size.id) as? TInteger)?.get(), times)
    }

    private fun lineOf(note: Note): String = listOf(
        note.contentId, note.contentHash.orEmpty(), note.size?.toString().orEmpty(),
        TIMES.joinToString(",") { note.times[it]?.toString().orEmpty() },
        note.deviceId, note.writtenAt.physicalTime.toString(), note.writtenAt.logicalCounter.toString(),
        note.notedAtMs.toString(), note.path,
    ).joinToString(SEPARATOR)

    /** `null` for a line this version cannot read. ⚠ The path comes last: it is the one field that can hold anything. */
    private fun noteOf(line: String): Note? {
        val fields = line.split(SEPARATOR, limit = 9)
        if (fields.size != 9 || fields[0].isEmpty()) return null
        val times = fields[3].split(',')
        if (times.size != TIMES.size) return null
        return Note(
            path = fields[8],
            contentId = fields[0],
            contentHash = fields[1].ifEmpty { null },
            size = fields[2].toLongOrNull(),
            times = TIMES.indices.mapNotNull { i -> times[i].toLongOrNull()?.let { TIMES[i] to it } }.toMap(),
            writtenAt = HlcStamp(fields[5].toLongOrNull() ?: return null, fields[6].toLongOrNull() ?: return null, fields[4]),
            notedAtMs = fields[7].toLongOrNull() ?: return null,
        )
    }

    companion object {
        /** How long a lost version may take to reach the relay: its device can be away from Wi-Fi for weeks. */
        const val KEEP_MS = 30L * 24 * 60 * 60 * 1000

        /** How many versions back this device remembers having replaced at one path. */
        private const val REPLACED_KEPT = 16

        /** What a file name may be long on Android, Linux and macOS, in bytes. */
        private const val NAME_MAX_BYTES = 255

        /** What no file name on Windows may hold, and so none that syncs to one. */
        private const val NOT_IN_A_NAME = "/\\:*?\"<>|"

        private const val NOTES = "/$COPY_CHECKS_FOLDER/conflicts"
        private const val ADDED = "/$COPY_CHECKS_FOLDER/conflict-copies"
        private const val SEPARATOR = "\t"
        private const val DEVICE_TYPE = "tenshu/identity/device"
        private const val DEVICE_NAME = "$DEVICE_TYPE/name"
        private val TIMES = listOf(File.LastModifiedAt.id, File.CreatedAt.id, File.ContentModifiedAt.id)

        private val draining = Mutex()

        /**
         * `stem (conflict, device).ext`, the name a conflict copy has on every platform, numbered from the second on.
         * ⚠ A device name can hold anything, and a file name must not hold a slash, a line break or what Windows
         * refuses. ⚠ Nor may it grow past what a disk takes: the row would save, and its bytes could never be written.
         * The file's own name gives way first, then the device's, and what comes after the dot last.
         */
        fun conflictName(name: String, device: String?, n: Int = 1): String {
            val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
            var by = device?.filter { it !in NOT_IN_A_NAME && !it.isISOControl() }?.trim()?.whole(40)?.takeIf { it.isNotEmpty() }
            var stem = name.substring(0, dot)
            var extension = name.substring(dot)
            fun built() = stem + " " + (if (by == null) "(conflict)" else "(conflict, $by)") + (if (n > 1) " $n" else "") + extension
            while (built().encodeToByteArray().size > NAME_MAX_BYTES) {
                when {
                    stem.length > 1 -> stem = stem.whole(stem.length - 1)
                    by != null -> by = by.whole(by.length - 1).trim().takeIf { it.isNotEmpty() }
                    extension.length > 1 -> extension = extension.whole(extension.length - 1)
                    else -> break
                }
            }
            return built()
        }

        /** The first [n] chars, without half of a character that takes two. */
        private fun String.whole(n: Int): String = take(n).let { if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it }

        /**
         * Remembers that an edit made on this device replaced [contentId] at [path]: that version did not lose to an
         * edit nobody had seen, so it is no conflict when it arrives once more. ⚠ The last [REPLACED_KEPT], not the
         * last alone: a device that was away while this one edited twice still sends the version before both.
         */
        fun replaced(fileDatabase: FileDatabase, path: String, contentId: String) {
            val ids = (replacedAt(fileDatabase, path) - contentId + contentId).takeLast(REPLACED_KEPT)
            fileDatabase.writeRawByteArray(replacedMarkOf(path), ids.joinToString("\n").encodeToByteArray())
        }

        private fun replacedAt(fileDatabase: FileDatabase, path: String): List<String> =
            fileDatabase.readBytes(replacedMarkOf(path))?.get()?.decodeToString()?.split('\n')?.filter { it.isNotEmpty() }.orEmpty()

        private fun replacedMarkOf(path: String) =
            "/$COPY_CHECKS_FOLDER/replaced/" + IncrementalSha256().apply { update(path.encodeToByteArray()) }.digest().toHexLower()
    }
}

/**
 * Notes a version that lost against an edit made here, and has its copy added on [scope] once that can be done.
 */
internal class ConflictCopyObserver(
    private val copies: ConflictCopies,
    scope: CoroutineScope,
) : LostWriteObserver {

    private val wanted = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch {
            var nextLookMs: Long? = null
            while (true) {
                val asked = nextLookMs?.let { withTimeoutOrNull(it) { wanted.receive() } != null } ?: true.also { wanted.receive() }
                val before = nextLookMs
                nextLookMs = when {
                    isSettled() -> null
                    asked || before == null -> FIRST_WAIT_MS
                    // ⚠ The content of a row can be days away.
                    else -> (before * 2).coerceAtMost(MAX_WAIT_MS)
                }
            }
        }
    }

    private suspend fun isSettled(): Boolean = try {
        copies.drain()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        // The notes are kept.
        println("ConflictCopies -> look failed: ${e::class.simpleName}")
        false
    }

    override fun onIncomingWriteLost(kept: Data, lost: Data, lostAt: HlcStamp) {
        if (copies.note(kept, lost, lostAt)) check()
    }

    override fun onDataSaved(data: Data, origin: WriteOrigin) = Unit

    override fun onDataDeleted(dataId: DataId, origin: WriteOrigin) = Unit

    /** Has what is noted looked at soon, and once, however often it is asked. */
    fun check() {
        wanted.trySend(Unit)
    }

    private companion object {
        const val FIRST_WAIT_MS = 30_000L
        const val MAX_WAIT_MS = 3_600_000L
    }
}
