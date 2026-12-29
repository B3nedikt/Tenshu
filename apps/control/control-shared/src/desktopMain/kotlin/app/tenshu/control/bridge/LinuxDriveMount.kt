package app.tenshu.control.bridge

import app.tenshu.linux.FuseAttributes
import app.tenshu.linux.FuseCaller
import app.tenshu.linux.FuseErrno
import app.tenshu.linux.FuseException
import app.tenshu.linux.FuseFileSystem
import app.tenshu.linux.FuseMountOptions
import app.tenshu.linux.FuseMountPointState
import app.tenshu.linux.FuseRead
import app.tenshu.linux.FuseReply
import app.tenshu.linux.FuseStatfs
import app.tenshu.linux.LinuxFuseMount
import app.tenshu.control.bridge.LinuxDriveWaits.Wait
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.Koin
import org.tenshu.core.collection.list.flow
import org.tenshu.core.collection.list.select
import org.tenshu.core.collection.list.toList
import org.tenshu.core.collection.list.traverse
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.common.proxy.BridgeException
import org.tenshu.core.file.Data
import org.tenshu.core.file.File
import org.tenshu.core.file.files
import org.tenshu.core.file.system.createFolder
import org.tenshu.core.file.system.deleteFile
import org.tenshu.storage.proxy.StorageCapacityHolder
import org.tenshu.core.file.system.moveFile
import org.tenshu.core.file.system.replaceFile
import org.tenshu.core.file.system.uploadFile
import org.tenshu.core.file.system.listSharedFolder
import org.tenshu.core.file.system.readSharedThumbnail
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.file.shared.SharedFileRow
import org.tenshu.core.file.GetStoredThumbnail
import org.tenshu.core.TByteArray
import org.tenshu.sync.placeSharedRealm
import org.tenshu.core.fold
import org.tenshu.file.client.fileService
import org.tenshu.sync.client.syncService
import org.tenshu.sync.closeContentStream
import org.tenshu.sync.openContentStream
import org.tenshu.sync.readContentRange
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * The default realm as a FUSE mount (`docs/proposals/desktop-linux-file-manager.md` F1 to F3).
 *
 * - Listings, sizes and dates come from the realm listing held in memory, never from the network (§3.4).
 * - A read is served from [cache] where it holds the range, else from the content stream, ranged, on an IO
 *   thread, and kept (§3.5). Nothing of the realm is written anywhere else.
 * - Each new listing is compared with the last: the kernel is told what went, came or changed, and the cache forgets
 *   content no row names any more (§3.7).
 * - Every open is logged with the process that made it (§7 (a)); nothing is checked against it, except that a
 *   thumbnailer is refused (§5.3): a picture of a file never downloads the file.
 * - Opening a folder to list it writes the freedesktop thumbnails of its photos, videos and PDFs from the stored still
 *   classes, and holds the open until they are there or [LinuxFuseMount.LISTING_WAIT_MILLIS] passes (§5.3, F2).
 * - With [staging], it is writable (§3.6, F3): see *Writes* below. Without, it is mounted read-only.
 * - Paths can be kept on this device (F4, [keep]): their files are downloaded whole and never evicted. [statusOf]
 *   says, per path, what the Nautilus extension draws as an emblem.
 *
 * **Writes.** What a program writes goes to [staging], encrypted, and reaches the realm when its last writer closes
 * the file: `uploadFile` for a new file, `replaceFile` when the realm still holds the version this edit was made from
 * (the one last served at that path), else a conflict copy beside it. Names, folders and deletes go to the realm at
 * once (deletes grouped, as moves to `/Trash`). The listing lags the replica, so each such change is also kept as a
 * [Patch] laid over every listing until a listing shows it.
 *
 * ⚠⚠ **No kernel notification is sent while a change the kernel asked for is unanswered, nor under [treeLock] or
 * [ops].** The kernel holds the folder's lock across an `unlink` or `rename` until it is answered, and a notification
 * about that folder waits for the same lock: sent from the code that answers, it never returns.
 *
 * Started and stopped by [LinuxDriveIntegration], behind the Settings switch.
 */
internal class LinuxDriveMount(
    private val koin: Koin,
    private val mountPoint: Path,
    private val cache: LinuxDriveCache,
    private val thumbnails: LinuxThumbnails?,
    private val log: (String) -> Unit,
    private val onEnded: (closedByUs: Boolean) -> Unit,
    private val staging: LinuxDriveStaging? = null,
    private val kernel: LinuxDriveKernel = LinuxDriveKernel.Fuse,
    private val waits: LinuxDriveWaits = LinuxDriveWaits.Timed,
    private val uploadWatch: LinuxDriveUploadWatch? = null,
) : FuseFileSystem {

    /** A row of the realm listing, or one a [Patch] or a write in progress stands in for. */
    internal data class Row(
        val path: String,
        val isFolder: Boolean,
        val size: Long,
        val modifiedAtMillis: Long,
        /** What the cache keys this file's bytes by; changes whenever they do. Empty for a folder. */
        val identity: String,
        /** `ProjectedFile.contentVersion`: what the conflict rule compares. Empty for a folder or a file not in the realm. */
        val version: String,
        val contentId: String?,
        /** Set for a member's placement and everything under it (PL2): a shared realm's row, read-only. */
        val shared: SharedSource? = null,
    )

    private class Node(val inode: Long, val row: Row) {
        val path get() = row.path
        val isFolder get() = row.isFolder
        val size get() = row.size
        val modifiedAtMillis get() = row.modifiedAtMillis
        val identity get() = row.identity
        /** In a realm; false for a file that is only being written here. */
        val inRealm get() = isFolder || row.version.isNotEmpty() || row.shared != null
        /** A member's placement folder: renamed, moved and removed as the placement, never as a realm folder. */
        val isPlacement get() = row.shared?.root == true
        /** Under a member's placement: nothing in it is written (P-D4). */
        val inPlacement get() = row.shared?.root == false
        val attributes get() = FuseAttributes(inode, isFolder, size, modifiedAtMillis)
    }

    private class Tree(val byInode: Map<Long, Node>, val children: Map<Long, Map<String, Long>>) {
        val totalBytes = byInode.values.sumOf { it.size }
        val identities: Set<String> = byInode.values.mapNotNullTo(HashSet()) { it.identity.ifEmpty { null } }
        val byPath: Map<String, Node> = byInode.values.associateBy { it.path }
    }

    /**
     * A change made here that a listing may not show yet: laid over every listing until one shows it, or for
     * [PATCH_MILLIS] at most.
     */
    private sealed class Patch(val until: Long) {
        /**
         * [moved]: the rows at and under [to] as they were when the move was made. ⚠ A listing during a folder move
         * can hold it at neither path (measured), so they stand in until a listing shows them all at [to].
         */
        class Move(val from: String, val to: String, val moved: List<Row>, until: Long) : Patch(until)
        class Remove(val path: String, until: Long) : Patch(until)
        class Put(val row: Row, until: Long) : Patch(until)
    }

    /** One open of one file. Its bytes are the [node]'s as it was at the open, or [pending]'s when it has them. */
    private class OpenFile(val node: Node, val caller: String, val pending: Pending? = null, val writer: Boolean = false) {
        val lock = Mutex()
        @Volatile var stream: String? = null
        @Volatile var local: ByteArray? = null
        @Volatile var logged = false
    }

    private enum class State { OPEN, COMMITTING, DONE, SUPERSEDED }

    /**
     * The new bytes of the file at [path], in [staged], until the realm has them. [base] is the realm version they were
     * made from (null: a new file), or, for one opened while an earlier upload of the same path was under way, that
     * upload's outcome ([baseAfter]). Until a write needs the old bytes, nothing is fetched ([materialized]).
     */
    private inner class Pending(
        @Volatile var path: String,
        val staged: LinuxDriveStaging.Staged,
        @Volatile var base: String?,
        val baseAfter: CompletableDeferred<String?>?,
        /** Where the bytes come from until [materialized]: a realm file, or an earlier [Pending] of the same path. */
        @Volatile var source: Any?,
        @Volatile var materialized: Boolean,
        size: Long,
        modifiedAtMillis: Long,
    ) {
        val lock = Mutex()
        @Volatile var state = State.OPEN
        @Volatile var size = size
        @Volatile var modifiedAtMillis = modifiedAtMillis
        @Volatile var dirty = false
        @Volatile var truncateRequested = false
        @Volatile var commitJob: Job? = null
        /** The code the realm refused its upload with, while it is held for that ([hold]); null otherwise. */
        @Volatile var refused: String? = null
        @Volatile var result = CompletableDeferred<String?>()
        val writers = AtomicInteger()
        /** Handles that read or write it, and a successor still to copy from it: its bytes stay while any remains. */
        val holders = AtomicInteger()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Inodes by kind and path (`D:` folders, `F:` files), never reused: a path that turns from a file into a folder
     * gets a new inode, so the kernel drops the old one instead of seeing its mode change, which it answers with EIO.
     * A rename carries the inode to the new path, as the kernel does.
     */
    private val inodes = ConcurrentHashMap<String, Long>().apply { put("D:", ROOT) }
    private val nextInode = AtomicLong(ROOT + 1)
    private val nextHandle = AtomicLong(1)
    private val open = ConcurrentHashMap<Long, OpenFile>()

    /** Files whose thumbnails are settled this run, by inode: the version they were settled at. */
    private val thumbnailed = ConcurrentHashMap<Long, String>()

    /** A folder's thumbnail work in flight, by inode, so a second open of it waits on the same work. */
    private val thumbnailing = ConcurrentHashMap<Long, CompletableFuture<Unit>>()

    private val thumbnailGate = Semaphore(THUMBNAIL_CONCURRENCY)

    /** Content that left the realm while a file still held it open: dropped from the cache once nothing does. */
    private val dropWhenClosed = ConcurrentHashMap.newKeySet<String>()

    /** The root's time: the mount's own start, rather than 1970 (§9.4). */
    private val startedAt = System.currentTimeMillis()
    @Volatile private var tree = Tree(mapOf(ROOT to rootNode()), mapOf(ROOT to emptyMap()))
    @Volatile private var mount: LinuxDriveKernel.Mounted? = null

    // --- write state ---------------------------------------------------------------------------------------

    /** The latest realm listing, parents first. */
    @Volatile private var rows: List<Row> = emptyList()

    // --- a member's placements (PL2) -------------------------------------------------------------------------

    /** The member's placements and their realms' trees, as last read; laid beside [rows] in every listing. */
    @Volatile private var sharedRows: List<Row> = emptyList()
    /** The last read, by realm: a realm's rows are kept when a later read of that realm fails. */
    private var placements: LinuxDrivePlacements.Snapshot = LinuxDrivePlacements.Snapshot.EMPTY
    /** The owner's shared folders, by path: drawn with a shared emblem (§4.8). */
    @Volatile private var ownerShared: Set<String> = emptySet()
    /** A nudge to read the placements again now, rather than at the next [PLACEMENT_POLL_MILLIS]. */
    private val placementsNudge = Channel<Unit>(Channel.CONFLATED)
    /** Paths whose clash with a personal entry was logged, so a poll does not log it again. */
    private val clashesLogged = ConcurrentHashMap.newKeySet<String>()

    /**
     * Deletes under a member's placement, answered and hidden but not carried out, by realm (§5): a file manager
     * removes a folder by emptying it first, so they wait for the placement's own `rmdir`, which un-files it. When it
     * does not come within [Wait.DELETE_QUIET] of the last one, they are undone and the files come back. ⚠ Guarded
     * by itself.
     */
    private val unfiling = HashMap<String, MutableList<Patch.Remove>>()
    private var unfilingRestore: Job? = null

    /**
     * The listing the kernel was last told about. A refresh without notifications builds from this one, not [rows]:
     * a listing that arrived meanwhile has its own refresh coming, whose notifications must not be swallowed.
     */
    @Volatile private var notifiedRows: List<Row> = emptyList()
    private val patches = CopyOnWriteArrayList<Patch>()
    private val pending = ConcurrentHashMap<String, Pending>()

    /** Taken by every structural change of [tree]; ⚠ no kernel notification is sent under it. */
    private val treeLock = Any()

    /** One realm write at a time, in the order the program made them; ⚠ no kernel notification is sent under it. */
    private val ops = Mutex()

    /**
     * One upload's bytes in the heap at a time. ⚠⚠ The file-service takes a whole `ByteArray`, and each file may be
     * up to [writeLimit] (a third of the heap): read before waiting for [ops], every file closed in one `cp` of
     * several, or sealed by an earlier run and uploaded at the start, was held at once, and Control ran out of
     * memory (at the start, again on every start). Taken before [Pending.lock] and [ops], never under either.
     */
    private val uploads = Mutex()

    /** The realm version last served at each path (§3.6 *"Last served at"*), kept in [staging] across restarts. */
    private val served = object : LinkedHashMap<String, String>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > SERVED_LIMIT
    }
    @Volatile private var servedSave: Job? = null

    /** Deletes held until the mount has been quiet for [Wait.DELETE_QUIET]; ⚠ taken and carried out under [ops]. */
    private val doomed = LinuxDriveHeldDeletes()
    private var doomedSince = 0L
    private var doomedFlush: Job? = null

    /** What is kept on this device (F4); ⚠ guarded by itself. Kept in [staging] across restarts. */
    private val pins = LinuxDrivePins(staging?.loadPins().orEmpty())
    @Volatile private var pinsSave: Job? = null

    /** The kept content's identities last handed to [cache]; recomputed when the tree or the pins change. */
    @Volatile private var keptIdentities: Set<String> = emptySet()
    /** ⚠ Held while [keptIdentities] is worked out and handed on, so an older answer never lands after a newer one. */
    private val keptLock = Any()

    /** Kept content that failed to download: when to try it again, backing off ([KEEP_RETRY_MILLIS] doubling). */
    private class KeepFailure(val attempts: Int, val nextAt: Long)
    private val keepFailures = java.util.concurrent.ConcurrentHashMap<String, KeepFailure>()
    @Volatile private var keepRetry: Job? = null

    /** A nudge to download what is kept and not here yet; one pass at a time. */
    private val keeping = Channel<Unit>(Channel.CONFLATED)

    private val writeLimit = LinuxDriveWrites.writeLimit()
    private val computer by lazy { LinuxDriveWrites.computerName() }

    /**
     * Mounts, and answers null; or answers what stands in the way at [mountPoint] and mounts nothing. Throws when the
     * realm cannot be listed yet: a mount that cannot answer its first `readdir` from memory is not made (§3.4).
     */
    fun start(): FuseMountPointState? {
        kernel.prepare(mountPoint)?.let { return it }
        val listed = runBlocking { firstListing() } ?: throw IllegalStateException("the realm could not be listed yet")
        rows = listed
        // A share that cannot be read yet is drawn at the next poll; the mount does not wait for it.
        runBlocking { runCatching { readPlacements() }.onFailure { log("drive-mount: placements not read yet: $it") } }
        staging?.let { recover(it) }
        // With notifications: the first listing is the one later refreshes build from (nothing is mounted to tell yet).
        refresh(notify = true)
        mount = kernel.mount(mountPoint, this, FuseMountOptions(readOnly = staging == null), log, onEnded)
        log("drive-mount: mounted at $mountPoint, ${listed.size} rows${if (staging == null) ", read-only" else ""}")
        thumbnails?.let { scope.launch { pruneThumbnails(it) } }
        scope.launch { watch() }
        scope.launch { watchPlacements() }
        scope.launch { for (nudge in keeping) runCatching { downloadKept() }.onFailure { if (it is CancellationException) throw it } }
        updateKept()
        // What an earlier run sealed and could not upload goes now (§3.8).
        for (p in pending.values) scheduleCommit(p, null)
        return null
    }

    /**
     * Unmounts first, while reads can still be answered; a program holding a file open keeps a lazily unmounted
     * session serving, and [read] answers it EIO from then on. Then carries the held deletes and the finished writes
     * to the realm, for [STOP_WAIT_MILLIS] at most: what is left stays sealed in staging for the next start (§3.8).
     */
    fun stop() {
        mount?.close()
        mount = null
        runBlocking {
            val finished = withTimeoutOrNull(STOP_WAIT_MILLIS) {
                flushDoomed()
                for (p in pending.values.toList()) {
                    p.commitJob?.cancelAndJoin()
                    commit(p)
                }
                true
            }
            if (finished == null) log("drive-mount: stopped with writes still to upload; they go at the next start")
            // ⚠ A close seals from a coroutine of its own, which the cancel below can come before: whatever is still to
            // upload is sealed here, or the next start would not have it.
            withTimeoutOrNull(STOP_WAIT_MILLIS) {
                for (p in pending.values.toList()) if (p.dirty && p.state == State.OPEN && p.writers.get() == 0) seal(p)
            }
            for (p in pending.values) if (p.writers.get() > 0) log("drive-mount: '${p.path}' was still open for writing; its edit is not kept")
            for (file in open.values) file.lock.withLock { file.stream?.let { closeStream(it) }; file.stream = null }
        }
        saveServed()
        savePins()
        open.clear()
        scope.cancel()
    }

    /**
     * Returns once nothing of a stopped mount runs any more. [stop] cancels and does not wait: a read held up in the
     * relay must not hold up Control's own stop. For whoever tears down what the mount ran over, and must not have a
     * late step of it reach into what comes next.
     */
    internal suspend fun join() = scope.coroutineContext.job.join()

    // --- the file system --------------------------------------------------------------------------------

    override fun lookup(parent: Long, name: String): FuseAttributes {
        val t = tree
        val inode = t.children[parent]?.get(name) ?: throw FuseException(FuseErrno.ENOENT, name)
        return attributesOf(t.byInode.getValue(inode))
    }

    override fun attributes(inode: Long): FuseAttributes =
        tree.byInode[inode]?.let(::attributesOf) ?: throw FuseException(FuseErrno.ENOENT, "$inode")

    override fun list(directory: Long): List<Pair<String, FuseAttributes>> {
        val t = tree
        val names = t.children[directory] ?: throw FuseException(FuseErrno.ENOTDIR, "$directory")
        return names.map { (name, inode) -> name to attributesOf(t.byInode.getValue(inode)) }
    }

    /** A file being written shows the size and date of what has been written. */
    private fun attributesOf(node: Node): FuseAttributes {
        if (node.isFolder) return node.attributes
        val p = pending[node.path]?.takeIf { it.dirty } ?: return node.attributes
        return FuseAttributes(node.inode, false, p.size, p.modifiedAtMillis)
    }

    override fun listingOpened(directory: Long, caller: FuseCaller): CompletionStage<*>? {
        val thumbnails = thumbnails ?: return null
        val t = tree
        val wanted = t.children[directory].orEmpty().values.mapNotNull { t.byInode[it] }
            .filter { !it.isFolder && it.inRealm && carriesStills(it.path) && thumbnailed[it.inode] != versionOf(it) }
        if (wanted.isEmpty() || !scope.isActive) return null
        val done = CompletableFuture<Unit>()
        thumbnailing.putIfAbsent(directory, done)?.let { return it }
        scope.launch(start = CoroutineStart.ATOMIC) {
            try {
                coroutineScope { for (node in wanted) launch { thumbnailGate.withPermit { settleThumbnail(thumbnails, node) } } }
            } finally {
                thumbnailing.remove(directory, done)
                done.complete(Unit)
            }
        }
        return done
    }

    /** Writes [node]'s thumbnails, or a failed entry when the realm has no still for it; leaves it for later on an error. */
    private suspend fun settleThumbnail(thumbnails: LinuxThumbnails, node: Node) {
        val file = mountPoint.resolve(node.path.trimStart('/'))
        val seconds = Math.floorDiv(node.modifiedAtMillis, 1000L)
        try {
            var settled = true
            if (!thumbnails.isCurrent(file, seconds, node.size)) {
                val shared = node.row.shared
                val still = if (shared != null) sharedStill(shared)
                else koin.fileSystem().storedThumbnail(node.path, LinuxThumbnails.SIZES.last().second)
                if (still == null || !thumbnails.write(file, seconds, node.size, still)) {
                    thumbnails.writeFailed(file, seconds, node.size)
                    // Not settled for this run: the still may arrive later; the failed entry stands for a while.
                    settled = false
                }
                // The file may have gone or changed while its still was fetched, after apply forgot its entries.
                val now = tree.byInode[node.inode]
                if (now == null || versionOf(now) != versionOf(node)) {
                    thumbnails.remove(file)
                    return
                }
            }
            if (settled) thumbnailed[node.inode] = versionOf(node)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            log("drive-mount: no thumbnail for '${node.path}' yet: $t")
        }
    }

    /**
     * The realm's size; free is what staging has room for, since every write passes through it first, and no more
     * than the plan has room for where that is known ([planFree]): a file manager checks it before a copy.
     */
    override fun statfs(): FuseStatfs {
        val t = tree
        val disk = staging?.let { runCatching { Files.getFileStore(mountPoint.parent ?: mountPoint).usableSpace }.getOrDefault(0L) } ?: 0L
        val free = minOf(disk, planFree() ?: disk)
        return FuseStatfs(totalBytes = t.totalBytes + free, freeBytes = free, files = t.byInode.size.toLong())
    }

    override fun open(inode: Long, caller: FuseCaller): Long {
        val node = tree.byInode[inode] ?: throw FuseException(FuseErrno.ENOENT, "$inode")
        if (node.isFolder) throw FuseException(FuseErrno.EISDIR, node.path)
        val who = describe(caller)
        // ⚠⚠ A thumbnailer reads the whole file to draw it, which downloads it: the stored still classes are what
        // the thumbnails are made of (listingOpened). Refused, GNOME records a failure and shows the generic icon.
        if (thumbnails != null && isThumbnailer(programOf(caller))) {
            log("drive-mount: refused '${node.path}' to $who")
            throw FuseException(FuseErrno.EACCES, "thumbnailers are not served")
        }
        val p = pending[node.path]?.takeIf { it.dirty }
        p?.holders?.incrementAndGet()
        val handle = nextHandle.getAndIncrement()
        open[handle] = OpenFile(node, who, p)
        if (p == null && node.inRealm && node.row.shared == null) served(node.path, node.row.version)
        log("drive-mount: open '${node.path}' by $who")
        return handle
    }

    override fun read(request: FuseRead) {
        val file = open[request.handle] ?: throw FuseException(FuseErrno.EIO, "unknown handle ${request.handle}")
        // ⚠ A launch on a cancelled scope never runs its body, which would leave the reading program hanging.
        if (!scope.isActive) throw FuseException(FuseErrno.EIO, "stopped")
        // ATOMIC: a stop that cancels the scope after the check above still runs the body, whose catch answers EIO.
        scope.launch(start = CoroutineStart.ATOMIC) {
            try {
                val p = file.pending
                val bytes = if (p != null && (!file.writer || p.materialized || p.truncateRequested || p.source is Pending)) {
                    p.lock.withLock {
                        settle(p)
                        // Not the realm's: the bytes of the upload it started from, which the realm may not have yet.
                        if (p.source is Pending) materialize(p)
                        if (p.materialized) p.staged.read(request.offset, request.size) else null
                    }
                } else {
                    null
                } ?: readRealm(file, request.offset, request.size).also {
                    // ⚠ The realm's bytes through a handle open for writing: this program has seen this version, as
                    // one that opened to read has. A handle opened emptied never gets here (§12.2).
                    if (file.writer) served(file.node.path, file.node.row.version)
                }
                request.reply(bytes)
            } catch (t: Throwable) {
                log("drive-mount: read '${file.node.path}' @${request.offset} failed: $t")
                request.fail(FuseErrno.EIO)
            }
        }
    }

    private suspend fun readRealm(file: OpenFile, offset: Long, size: Int): ByteArray {
        val node = file.node
        if (!node.inRealm) throw IllegalStateException("'${node.path}' has no bytes yet")
        return file.lock.withLock { cache.read(node.identity, node.size, offset, size) { o, length -> fetch(file, o, length) } }
    }

    override fun release(inode: Long, handle: Long) {
        val file = open.remove(handle) ?: return
        val identity = file.node.identity
        if (identity in dropWhenClosed && open.values.none { it.node.identity == identity }) {
            dropWhenClosed.remove(identity)
            if (identity !in tree.identities) cache.drop(identity)
        }
        file.pending?.let { p ->
            if (file.writer && p.writers.decrementAndGet() == 0 && p.dirty && p.state == State.OPEN) {
                if (scope.isActive) scope.launch { seal(p) }
                scheduleCommit(p, Wait.COMMIT_SETTLE)
            }
            letGo(p)
            if (scope.isActive) scope.launch { dropUnused(p) }
        }
        if (!scope.isActive) return
        scope.launch { file.lock.withLock { file.stream?.let { closeStream(it) }; file.stream = null } }
    }

    /**
     * Forgets a write that was opened and never made (`touch`, an editor that opened read-write and saved elsewhere),
     * once nothing holds it. ⚠ Left in [pending] it would be the next edit's start: checked against the version of
     * this open, and drawn at its path after another device deleted the file. Behind [Pending.lock], so a write
     * still being answered has set [Pending.dirty] first.
     */
    private suspend fun dropUnused(p: Pending) {
        val dropped = p.lock.withLock {
            synchronized(treeLock) {
                if (p.state != State.OPEN || p.dirty || p.writers.get() > 0 || p.holders.get() > 0) return@withLock false
                pending.remove(p.path, p)
                supersede(p)
                true
            }
        }
        // Drawn only because of it, when the realm has nothing there any more.
        if (dropped && tree.byPath[p.path]?.inRealm == false) refresh(notify = true)
    }

    // --- writes (§3.6) -----------------------------------------------------------------------------------

    override fun openForWrite(inode: Long, caller: FuseCaller, truncate: Boolean): Long {
        val node = tree.byInode[inode] ?: throw FuseException(FuseErrno.ENOENT, "$inode")
        if (node.isFolder) throw FuseException(FuseErrno.EISDIR, node.path)
        if (node.row.shared != null) throw FuseException(FuseErrno.EROFS, "'${node.path}' is shared with you, read-only")
        if (!truncate && node.size > writeLimit) throw FuseException(FuseErrno.EFBIG, "'${node.path}' is too large to change here")
        val p = pendingFor(node, writer = true)
        p.commitJob?.cancel()
        if (truncate) {
            p.truncateRequested = true
            p.size = 0
            p.dirty = true
            p.modifiedAtMillis = System.currentTimeMillis()
        }
        val handle = nextHandle.getAndIncrement()
        val who = describe(caller)
        open[handle] = OpenFile(node, who, p, writer = true)
        log("drive-mount: open '${node.path}' for writing by $who${if (truncate) ", emptied" else ""}")
        return handle
    }

    /**
     * The write in progress at [node]'s path, or a new one: from the realm file, or from an upload under way. Held
     * (and with [writer], written) before [treeLock] is let go: ⚠ a commit decides under the same lock that nothing
     * writes, so a count taken after it could let a write land in bytes already uploaded.
     */
    private fun pendingFor(node: Node, writer: Boolean): Pending {
        val store = staging ?: throw FuseException(FuseErrno.EROFS, "read-only")
        synchronized(treeLock) {
            val existing = pending[node.path]
            if (existing != null && existing.state == State.OPEN) {
                existing.holders.incrementAndGet()
                if (writer && existing.writers.getAndIncrement() == 0) {
                    // Sealed at its last close: written again, the record no longer names its chunks.
                    existing.staged.unseal()
                }
                return existing
            }
            val now = System.currentTimeMillis()
            val next = if (existing != null && existing.state == State.COMMITTING) {
                // Its upload is under way: this edit starts from its bytes, and from whatever the upload leaves.
                existing.holders.incrementAndGet()
                Pending(node.path, store.create(), existing.base, existing.result, existing, false, existing.size, existing.modifiedAtMillis)
            } else if (node.inRealm) {
                Pending(node.path, store.create(), servedAt(node.path) ?: node.row.version, null, node, false, node.size, node.modifiedAtMillis)
            } else {
                // A file only this mount has, whose write finished and was dropped: nothing to start from.
                Pending(node.path, store.create(), null, null, null, true, 0, now)
            }
            next.holders.incrementAndGet()
            if (writer) next.writers.incrementAndGet()
            pending[node.path] = next
            return next
        }
    }

    override fun create(parent: Long, name: String, caller: FuseCaller, reply: FuseReply) {
        val store = staging ?: return reply.fail(FuseErrno.EROFS)
        val folder = folderOf(parent)
        if (folder.row.shared != null) throw FuseException(FuseErrno.EROFS, "'${folder.path}' is shared with you, read-only")
        if (tree.children[parent]?.containsKey(name) == true) throw FuseException(FuseErrno.EEXIST, name)
        val path = LinuxDriveWrites.childPath(folder.path, name)
        val now = System.currentTimeMillis()
        val p = Pending(path, store.create(), null, null, null, true, 0, now)
        p.dirty = true
        p.writers.incrementAndGet()
        p.holders.incrementAndGet()
        synchronized(treeLock) {
            pending.put(path, p)?.let { supersede(it) }
        }
        refresh(notify = false)
        val node = tree.byPath[path] ?: throw FuseException(FuseErrno.EIO, "'$path' did not appear")
        val handle = nextHandle.getAndIncrement()
        val who = describe(caller)
        open[handle] = OpenFile(node, who, p, writer = true)
        log("drive-mount: create '$path' by $who")
        reply.created(attributesOf(node), handle)
    }

    override fun write(inode: Long, handle: Long, offset: Long, bytes: ByteArray, caller: FuseCaller, reply: FuseReply) {
        val file = open[handle]?.takeIf { it.writer } ?: throw FuseException(FuseErrno.EIO, "not open for writing")
        val p = file.pending ?: throw FuseException(FuseErrno.EIO, "no write in progress")
        if (offset + bytes.size > writeLimit) throw FuseException(FuseErrno.EFBIG, "'${p.path}' would pass ${writeLimit} bytes")
        later(reply, "write '${p.path}'") {
            p.lock.withLock {
                settle(p)
                materialize(p)
                p.staged.write(offset, bytes)
                p.size = p.staged.size
                p.dirty = true
                p.modifiedAtMillis = System.currentTimeMillis()
            }
            reply.written(bytes.size)
        }
    }

    override fun setAttributes(inode: Long, handle: Long?, size: Long?, modifiedAtMillis: Long?, caller: FuseCaller, reply: FuseReply) {
        val node = tree.byInode[inode] ?: throw FuseException(FuseErrno.ENOENT, "$inode")
        if (node.isFolder || (size == null && modifiedAtMillis == null)) return reply.attributes(attributesOf(node))
        if (node.row.shared != null) {
            // A date set on a shared file changes nothing anywhere (`cp -p`, `touch`): answered, as for a realm file.
            if (size == null) return reply.attributes(attributesOf(node))
            throw FuseException(FuseErrno.EROFS, "'${node.path}' is shared with you, read-only")
        }
        if (size == null) {
            // A date: kept for a write in progress (its upload carries it), and changes nothing in the realm otherwise.
            pending[node.path]?.takeIf { it.dirty }?.let { it.modifiedAtMillis = modifiedAtMillis!! }
            return reply.attributes(attributesOf(node))
        }
        if (size > writeLimit) throw FuseException(FuseErrno.EFBIG, "'${node.path}' would pass $writeLimit bytes")
        val held = handle?.let { open[it]?.pending }
        val p = held ?: pendingFor(node, writer = false)
        later(reply, "truncate '${node.path}'") {
            try {
                p.lock.withLock {
                    settle(p)
                    if (size == 0L) {
                        p.staged.truncate(0)
                        p.materialized = true
                        letGoOfSource(p)
                    } else {
                        materialize(p)
                        p.staged.truncate(size)
                    }
                    p.size = size
                    p.dirty = true
                    p.modifiedAtMillis = modifiedAtMillis ?: System.currentTimeMillis()
                }
            } finally {
                // A truncate by name, with nothing open: this is the whole change.
                if (held == null) {
                    if (p.writers.get() == 0 && p.dirty) {
                        seal(p)
                        scheduleCommit(p, Wait.COMMIT_SETTLE)
                    }
                    letGo(p)
                    scope.launch { dropUnused(p) }
                }
            }
            reply.attributes(attributesOf(tree.byInode[inode] ?: node))
        }
    }

    override fun flush(inode: Long, handle: Long, reply: FuseReply) = sync(handle, reply)

    override fun fsync(inode: Long, handle: Long, reply: FuseReply) = sync(handle, reply)

    /** Puts what is held in memory on disk; uploading waits for the close. */
    private fun sync(handle: Long, reply: FuseReply) {
        val p = open[handle]?.pending ?: return reply.ok()
        later(reply, "sync '${p.path}'") {
            p.lock.withLock { p.staged.flush() }
            reply.ok()
        }
    }

    override fun mkdir(parent: Long, name: String, caller: FuseCaller, reply: FuseReply) {
        if (staging == null) return reply.fail(FuseErrno.EROFS)
        val folder = folderOf(parent)
        if (folder.row.shared != null) throw FuseException(FuseErrno.EROFS, "'${folder.path}' is shared with you, read-only")
        // The freedesktop trash is not made here: the file manager then offers to delete for good (§5.4).
        if (parent == ROOT && LinuxDriveWrites.isRefusedTopFolder(name)) throw FuseException(FuseErrno.EPERM, name)
        if (tree.children[parent]?.containsKey(name) == true) throw FuseException(FuseErrno.EEXIST, name)
        val path = LinuxDriveWrites.childPath(folder.path, name)
        later(reply, "mkdir '$path'") {
            ops.withLock {
                flushDoomedAt(path)
                koin.fileSystem().createFolder(path).orThrowWrite("createFolder", path)
                patches += Patch.Put(Row(path, true, 0, System.currentTimeMillis(), "", "", null), patchDeadline())
            }
            refresh(notify = false)
            log("drive-mount: made folder '$path' by ${describe(caller)}")
            reply.entry(attributesOf(tree.byPath[path] ?: throw FuseException(FuseErrno.EIO, "'$path' did not appear")))
        }
    }

    override fun unlink(parent: Long, name: String, caller: FuseCaller, reply: FuseReply) {
        if (staging == null) return reply.fail(FuseErrno.EROFS)
        val node = childOf(parent, name)
        if (node.isFolder) throw FuseException(FuseErrno.EISDIR, name)
        if (node.inPlacement) return holdUnfiling(node, describe(caller), reply)
        remove(node, describe(caller), reply)
    }

    override fun rmdir(parent: Long, name: String, caller: FuseCaller, reply: FuseReply) {
        if (staging == null) return reply.fail(FuseErrno.EROFS)
        val node = childOf(parent, name)
        if (!node.isFolder) throw FuseException(FuseErrno.ENOTDIR, name)
        if (tree.children[node.inode].orEmpty().isNotEmpty()) throw FuseException(FuseErrno.ENOTEMPTY, name)
        if (node.inPlacement) return holdUnfiling(node, describe(caller), reply)
        if (node.isPlacement) {
            return later(reply, "remove '${node.path}' from Tenshu Drive") {
                try {
                    unplace(node, describe(caller))
                } catch (e: FuseException) {
                    // The held deletes are back; the kernel hears of them only once this rmdir is answered.
                    reply.fail(e.errno)
                    refresh(notify = true)
                    return@later
                }
                reply.ok()
            }
        }
        remove(node, describe(caller), reply)
    }

    // --- a member's placement (PL2) -------------------------------------------------------------------------

    /**
     * A delete under a member's placement: answered, and hidden, but nothing in the realm changes (P-D4). It waits for
     * the placement's own `rmdir`, which un-files the share (a file manager deletes a folder by emptying it first,
     * §5); with none within [Wait.DELETE_QUIET] of the last such delete, every one is undone and the files return.
     */
    private fun holdUnfiling(node: Node, who: String, reply: FuseReply) {
        val realm = node.row.shared!!.realmId
        val patch = Patch.Remove(node.path, Long.MAX_VALUE)
        synchronized(unfiling) {
            unfiling.getOrPut(realm) { mutableListOf() } += patch
            unfilingRestore?.cancel()
            if (scope.isActive) unfilingRestore = scope.launch {
                waits.pass(Wait.DELETE_QUIET)
                restoreUnfiling()
            }
        }
        patches += patch
        refresh(notify = false)
        log("drive-mount: '${node.path}' is shared with you; held until its placement is removed, by $who")
        reply.ok()
    }

    /**
     * The deletes held under placements that were not removed: undone, so the kernel and the file manager redraw them.
     * ⚠ Without [notify] while a kernel call under the placement is unanswered: the note would wait on that call's lock.
     */
    private fun restoreUnfiling(realm: String? = null, notify: Boolean = true) {
        val undone = synchronized(unfiling) {
            val taken = if (realm != null) listOfNotNull(unfiling.remove(realm)) else unfiling.values.toList().also { unfiling.clear() }
            taken.flatten()
        }
        if (undone.isEmpty()) return
        patches.removeAll(undone.toSet())
        log("drive-mount: ${undone.size} deletes under a shared folder undone: it is read-only")
        refresh(notify = notify)
    }

    /**
     * Removes the member's placement at [node] (P-D5): the share stays in *Shared with me*, and *Add* brings it back.
     * Its folder leaves the mount at once; the deletes held under it are dropped, the folder's removal covers them.
     * When Control refuses, the held deletes are undone with the kernel **not** told: the caller tells it, outside
     * [ops] and after answering any kernel call that is waiting.
     */
    private suspend fun unplace(node: Node, who: String) {
        val realm = node.row.shared?.takeIf { it.root }?.realmId ?: throw FuseException(FuseErrno.EINVAL, node.path)
        val patch = Patch.Remove(node.path, patchDeadline())
        ops.withLock {
            koin.get<TenshuClient>().syncService.placeSharedRealm(realm, parentPath = null, name = null).fold(
                onSuccess = {},
                onFailure = {
                    restoreUnfiling(realm, notify = false)
                    log("drive-mount: '${node.path}' could not be removed from Tenshu Drive: $it")
                    throw FuseException(FuseErrno.EPERM, "placeSharedRealm: $it")
                },
            )
            patches += patch
        }
        val held = synchronized(unfiling) { unfiling.remove(realm).orEmpty() }
        patches.removeAll(held.toSet())
        refresh(notify = false)
        placementsNudge.trySend(Unit)
        log("drive-mount: removed the shared folder '${node.path}' from Tenshu Drive, by $who")
    }

    /**
     * *Remove from Tenshu Drive*, from the Nautilus extension: the placement at [path], whatever it holds. ⚠ Not in a
     * kernel call, so the kernel is told at once.
     */
    fun unplace(path: String): String {
        val node = nodeAt(path)?.takeIf { it.isPlacement } ?: return "not-a-placement"
        if (staging == null || !scope.isActive) return "failed"
        return runBlocking {
            try {
                unplace(node, "the file manager's menu")
                refresh(notify = true)
                "ok"
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                refresh(notify = true)
                "failed"
            }
        }
    }

    /**
     * A move or rename of the member's placement folder: a new location for the placement, through `placeSharedRealm`
     * (§4.5), never `moveFile`, since no personal folder is there. Control refuses a target in the Trash, inside a
     * shared folder or a placement, or at a taken path; the mount refuses those first, in its own terms.
     */
    private fun replace(node: Node, folder: Node, newName: String, target: Node?, who: String, reply: FuseReply) {
        val realm = node.row.shared!!.realmId
        val from = node.path
        val to = LinuxDriveWrites.childPath(folder.path, newName)
        if (folder.row.shared != null) throw FuseException(FuseErrno.EROFS, "'${folder.path}' is shared with you, read-only")
        if (target != null) throw FuseException(FuseErrno.EEXIST, newName)
        if (folder.path.isEmpty() && LinuxDriveWrites.isRefusedTopFolder(newName)) throw FuseException(FuseErrno.EPERM, newName)
        if (ExplorerLocalOps.isTrashed(to) || LinuxDrivePlacements.rootOf(to, ownerShared) != null) {
            throw FuseException(FuseErrno.EPERM, "a shared folder cannot go to '$to'")
        }
        later(reply, "move '$from'") {
            ops.withLock {
                val patch = synchronized(treeLock) {
                    Patch.Move(from, to, emptyList(), patchDeadline()).also {
                        carryInodes(from, to, folder = true)
                        patches += it
                    }
                }
                koin.get<TenshuClient>().syncService.placeSharedRealm(realm, folder.path.ifEmpty { "/" }, newName).fold(
                    onSuccess = {},
                    onFailure = {
                        synchronized(treeLock) {
                            patches.remove(patch)
                            carryInodes(to, from, folder = true)
                        }
                        refresh(notify = false)
                        log("drive-mount: the shared folder '$from' could not move to '$to': $it")
                        throw FuseException(FuseErrno.EPERM, "placeSharedRealm: $it")
                    },
                )
            }
            refresh(notify = false)
            placementsNudge.trySend(Unit)
            log("drive-mount: shared folder '$from' -> '$to' by $who")
            reply.ok()
        }
    }

    /**
     * A delete: inside `/Trash` for good, at once; elsewhere a move to `/Trash`, held until the mount has been quiet
     * for [Wait.DELETE_QUIET] so that a folder emptied and removed moves whole (§3.6). A file only this mount has
     * is just dropped.
     */
    private fun remove(node: Node, who: String, reply: FuseReply) {
        val path = node.path
        val uploading = synchronized(treeLock) {
            val p = pending.remove(path)
            p?.let { supersede(it) }
            p?.takeIf { it.state == State.COMMITTING }
        }
        if (uploading != null && !node.inRealm) {
            // Its first upload is under way: once it lands, it is deleted like any realm file (to the Trash).
            later(reply, "delete '$path'") {
                uploading.result.await()
                patches += Patch.Remove(path, patchDeadline())
                doom(path, isFolder = false)
                refresh(notify = false)
                log("drive-mount: '$path' goes to the Trash once uploaded, by $who")
                reply.ok()
            }
            return
        }
        if (!node.inRealm) {
            refresh(notify = false)
            log("drive-mount: dropped '$path', never uploaded, by $who")
            return reply.ok()
        }
        if (ExplorerLocalOps.isTrashed(path)) {
            later(reply, "delete '$path'") {
                ops.withLock {
                    koin.fileSystem().deleteFile(path).orThrowWrite("deleteFile", path)
                    patches += Patch.Remove(path, patchDeadline())
                }
                refresh(notify = false)
                log("drive-mount: deleted '$path' for good, by $who")
                reply.ok()
            }
            return
        }
        patches += Patch.Remove(path, patchDeadline())
        doom(path, node.isFolder)
        if (synchronized(pins) { pins.unpin(path) }) schedulePinsSave()
        refresh(notify = false)
        log("drive-mount: '$path' goes to the Trash, by $who")
        reply.ok()
    }

    override fun rename(parent: Long, name: String, newParent: Long, newName: String, noReplace: Boolean, caller: FuseCaller, reply: FuseReply) {
        if (staging == null) return reply.fail(FuseErrno.EROFS)
        val node = childOf(parent, name)
        val folder = folderOf(newParent)
        val from = node.path
        val to = LinuxDriveWrites.childPath(folder.path, newName)
        if (from == to) return reply.ok()
        if (to.startsWith("$from/")) throw FuseException(FuseErrno.EINVAL, "'$from' into itself")
        if (node.inPlacement) throw FuseException(FuseErrno.EROFS, "'$from' is shared with you, read-only")
        val replaced = tree.children[newParent]?.get(newName)?.let { tree.byInode[it] }
        if (node.isPlacement) return replace(node, folder, newName, replaced, describe(caller), reply)
        if (folder.row.shared != null) throw FuseException(FuseErrno.EROFS, "'${folder.path}' is shared with you, read-only")
        if (replaced?.row?.shared != null) throw FuseException(FuseErrno.EEXIST, newName)
        if (newParent == ROOT && node.isFolder && LinuxDriveWrites.isRefusedTopFolder(newName)) throw FuseException(FuseErrno.EPERM, newName)
        val target = tree.children[newParent]?.get(newName)?.let { tree.byInode[it] }
        if (target != null) {
            if (noReplace) throw FuseException(FuseErrno.EEXIST, newName)
            if (node.isFolder && !target.isFolder) throw FuseException(FuseErrno.ENOTDIR, newName)
            if (!node.isFolder && target.isFolder) throw FuseException(FuseErrno.EISDIR, newName)
            if (target.isFolder && tree.children[target.inode].orEmpty().isNotEmpty()) throw FuseException(FuseErrno.ENOTEMPTY, newName)
        }
        val who = describe(caller)
        val moving = pending[from]
        // A file only this mount has (an editor's temp file, say) moves in memory: nothing of it is in the realm.
        if (!node.inRealm && moving != null && moving.state == State.OPEN) {
            synchronized(treeLock) {
                // ⚠⚠ The editor's save: the conflict check is against what was last served at the TARGET (§3.6).
                moving.base = if (target != null && target.inRealm) servedAt(to) ?: target.row.version else null
                pending.remove(from, moving)
                pending.put(to, moving)?.let { supersede(it) }
                moving.path = to
                carryInodes(from, to, folder = false)
            }
            refresh(notify = false)
            log("drive-mount: '$from' -> '$to' by $who${if (target != null) ", over the old one" else ""}")
            if (moving.writers.get() == 0 && moving.dirty) {
                scope.launch { seal(moving) }
                scheduleCommit(moving, Wait.COMMIT_SETTLE)
            }
            return reply.ok()
        }
        later(reply, "rename '$from'") {
            // An upload of it under way finishes first: the move must find it in the realm.
            moving?.takeIf { it.state == State.COMMITTING }?.result?.await()
            ops.withLock {
                val fs = koin.fileSystem()
                flushDoomedAt(to)
                // ⚠⚠ A folder too, though the check above found it empty: that check reads the tree as drawn, where
                // a file whose delete is still held is hidden, and the listing lags. `deleteFile` on a folder is
                // recursive and for good; in the Trash, whatever was in it after all can be put back.
                if (target != null && target.inRealm) trash(to, target.isFolder)
                // ⚠⚠ Laid down BEFORE the move: the listing can show it first, and a refresh then would give the new
                // path a new inode while the kernel holds the old one for it (measured: a renamed folder read as
                // missing, then as not a folder). Undone if the realm refuses.
                val patch = synchronized(treeLock) {
                    val moved = tree.byInode.values.mapNotNull { n ->
                        // ⚠ Not a placement under it: Control carries it along, or to the top level when the folder
                        // goes into a share (`followSharedRoots`); the next read of the placements says which.
                        if (!n.inRealm || n.row.shared != null) return@mapNotNull null
                        LinuxDriveWrites.moved(n.path, from, to)?.let { n.row.copy(path = it) }
                    }
                    Patch.Move(from, to, moved, patchDeadline())
                }
                synchronized(treeLock) {
                    pending.remove(to)?.let { supersede(it) }
                    movePaths(from, to)
                    carryInodes(from, to, node.isFolder)
                    patches += patch
                }
                try {
                    fs.moveFile(from, to).orThrowWrite("moveFile", "$from -> $to")
                } catch (t: Throwable) {
                    synchronized(treeLock) {
                        patches.remove(patch)
                        movePaths(to, from)
                        carryInodes(to, from, node.isFolder)
                    }
                    refresh(notify = false)
                    throw t
                }
            }
            refresh(notify = false)
            if (node.isFolder) placementsNudge.trySend(Unit)
            log("drive-mount: '$from' -> '$to' by $who${if (target != null) ", over the old one" else ""}")
            reply.ok()
        }
    }

    // --- commits --------------------------------------------------------------------------------------------

    /**
     * [after]: null for at once. ⚠ Behind the commit it replaces: cancelled while uploading, that one is still
     * `COMMITTING` until it has put the write back, and a commit that found it so would return and leave the write
     * with nothing to upload it.
     */
    private fun scheduleCommit(p: Pending, after: Wait?) {
        if (!scope.isActive) return
        synchronized(p) {
            val replaced = p.commitJob
            replaced?.cancel()
            p.commitJob = scope.launch {
                replaced?.join()
                after?.let { waits.pass(it) }
                runCatching { commit(p) }.onFailure { if (it is CancellationException) throw it }
            }
        }
    }

    /**
     * Uploads [p] once nothing writes it: as a new file, over the realm's when that is still the version the edit was
     * made from, else beside it as a conflict copy (§3.6, F-D4). A temporary name waits for a rename (or the delete).
     */
    private suspend fun commit(p: Pending) {
        if (p.state != State.OPEN || p.writers.get() > 0 || !p.dirty) return
        if (LinuxDriveWrites.isTemporary(p.path.substringAfterLast('/'))) return
        val base = p.baseAfter?.await() ?: p.base.takeIf { p.baseAfter == null }
        val result: CompletableDeferred<String?>
        synchronized(treeLock) {
            if (p.state != State.OPEN || p.writers.get() > 0) return
            p.state = State.COMMITTING
            result = p.result
        }
        var invalidate: Long? = null
        try {
            var uploaded = 0
            val outcome = uploads.withLock {
                val bytes = p.lock.withLock {
                    settle(p)
                    materialize(p)
                    p.staged.flush()
                    p.staged.readAll()
                }
                uploaded = bytes.size
                check(bytes.size.toLong() == p.size) { "'${p.path}' staged ${bytes.size} bytes, wrote ${p.size}" }
                try {
                    uploadWatch?.read(p.path, bytes.size)
                    ops.withLock {
                        val fs = koin.fileSystem()
                        val path = p.path
                        val parent = path.substringBeforeLast('/').ifEmpty { "/" }
                        val name = path.substringAfterLast('/')
                        flushDoomedAt(path)
                        val row = readRow(path)
                        val written = when {
                            row == null -> {
                                ensureFolder(parent)
                                fs.uploadFile(parent, name, bytes, sourceModifiedAt = p.modifiedAtMillis).orThrowWrite("uploadFile", path)
                                path
                            }
                            !row.isFolder && base != null && row.version == base -> {
                                fs.replaceFile(parent, name, bytes).orThrowWrite("replaceFile", path)
                                path
                            }
                            else -> {
                                // ⚠⚠ The realm moved on since this edit's version: never over it, beside it (D-X3-2).
                                val taken = rows.filter { it.path.substringBeforeLast('/').ifEmpty { "/" } == parent }
                                    .mapTo(HashSet()) { it.path.substringAfterLast('/') } + tree.byPath.keys.filter {
                                    it.substringBeforeLast('/').ifEmpty { "/" } == parent
                                }.map { it.substringAfterLast('/') }
                                val copy = ExplorerWrites.conflictName(name, computer, taken)
                                fs.uploadFile(parent, copy, bytes, sourceModifiedAt = p.modifiedAtMillis).orThrowWrite("uploadFile", "$parent/$copy")
                                log("drive-mount: '$path' changed in the realm since it was opened; this edit is '$copy'")
                                LinuxDriveWrites.childPath(parent.trimEnd('/'), copy)
                            }
                        }
                        val now = readRow(written)
                        synchronized(treeLock) {
                            if (now != null) patches += Patch.Put(now, patchDeadline())
                            // The path itself keeps the realm's version: what the kernel cached of this edit there goes.
                            if (written != path && row != null && !row.isFolder) patches += Patch.Put(row, patchDeadline())
                        }
                        if (written == path && now != null) served(path, now.version)
                        if (written != path) invalidate = inodes["F:${path.trimStart('/')}"]
                        Triple(written, now, row)
                    }
                } finally {
                    uploadWatch?.released(p.path)
                }
            }
            p.state = State.DONE
            // ⚠⚠ After a conflict copy, an edit that started from these bytes has no realm version of its own: none,
            // so its upload is a conflict copy too rather than a replace of the other device's version.
            result.complete(if (outcome.first == p.path) outcome.second?.version else null)
            synchronized(treeLock) { pending.remove(p.path, p) }
            log("drive-mount: uploaded '${outcome.first}' ($uploaded bytes)")
            letGo(p, released = false)
        } catch (e: CancellationException) {
            if (p.state == State.COMMITTING) reopen(p, base)
            throw e
        } catch (t: Throwable) {
            val lasting = (t as? BridgeException)?.code?.takeIf { LinuxDriveWrites.isLastingRefusal(it) }
            if (p.state == State.COMMITTING) reopen(p, base)
            if (lasting != null) {
                hold(p, lasting, t)
            } else {
                p.refused = null
                log("drive-mount: '${p.path}' could not be uploaded, trying again later: $t")
                if (p.state == State.OPEN) scheduleCommit(p, Wait.COMMIT_RETRY)
            }
        }
        refresh(notify = true)
        invalidate?.let { inode -> mount?.invalidateInode(inode) }
    }

    /**
     * An upload the realm refused for a reason that waiting does not change (§3.6): its bytes stay sealed in staging,
     * the file stays drawn, and no clock tries it again. It goes at the next start, when it is written again, and
     * from [retryHeld]. Said once for as long as the reason is the same.
     */
    private fun hold(p: Pending, code: String, t: Throwable) {
        if (p.state != State.OPEN) return
        if (p.refused != code) {
            val why = if (code == "over_quota") "no room in the plan for its ${p.size} bytes" else "nowhere to put it ($t)"
            log("drive-mount: '${p.path}' is not uploaded: $why. It stays on this device and goes when that changes")
        }
        p.refused = code
    }

    /**
     * Uploads held by [hold] whose reason may be gone: for room, when the plan's figures now have it ([planFree]);
     * for a missing folder, when [listed] (a new listing) no longer shows a file where the folder would be. ⚠ Never
     * unconditionally: each try reads the whole file into the heap.
     */
    private fun retryHeld(listed: Boolean) {
        for (p in pending.values) {
            val code = p.refused ?: continue
            if (p.state != State.OPEN || p.writers.get() > 0 || p.commitJob?.isActive == true) continue
            val may = when (code) {
                "over_quota" -> planFree()?.let { it >= p.size } ?: listed
                else -> listed && tree.byPath[p.path.substringBeforeLast('/').ifEmpty { "/" }]?.isFolder != false
            }
            if (may) scheduleCommit(p, null)
        }
    }

    /**
     * What the plan still has room for, as the file-service measures an upload: the limit less what the relay holds
     * and what is queued to reach it; nothing while the relay refuses writes. Null where that is not known or there
     * is no plan, which refuses no upload (local-first).
     */
    private fun planFree(): Long? {
        val holder = koin.getOrNull<StorageCapacityHolder>() ?: return null
        val figures = holder.figures?.takeIf { it.hasStorage } ?: return null
        if (holder.relayRejected) return 0L
        return (figures.limitBytes - figures.usedBytes - holder.queuedContentBytes).coerceAtLeast(0L)
    }

    /** After a failed upload: open again, or handed on whole to the edit that began meanwhile. */
    private fun reopen(p: Pending, base: String?) {
        synchronized(treeLock) {
            val successor = pending[p.path]
            p.result.complete(base)
            if (successor === p) {
                p.state = State.OPEN
                p.result = CompletableDeferred()
            } else {
                // The successor started from these bytes: it carries this edit.
                p.state = State.SUPERSEDED
                letGo(p, released = false)
            }
        }
    }

    /**
     * Sealed: complete, so a later start has it and uploads it if this run does not (§3.8). A temporary name too: it
     * is never uploaded under that name ([commit]), and stays on this device until it is renamed or deleted.
     */
    private suspend fun seal(p: Pending) {
        runCatching {
            p.lock.withLock {
                // Written again since the close that asked for this: the next close seals it.
                if (p.state != State.OPEN || p.writers.get() > 0) return@withLock
                settle(p)
                materialize(p)
                p.staged.seal(LinuxDriveStaging.Record(p.path, p.base, p.modifiedAtMillis, p.staged.size))
            }
        }.onFailure { if (it is CancellationException) throw it else log("drive-mount: '${p.path}' could not be sealed: $it") }
    }

    /** An emptying asked for at the open, applied before anything else touches the bytes. */
    private fun settle(p: Pending) {
        if (!p.truncateRequested) return
        p.truncateRequested = false
        p.staged.truncate(0)
        p.materialized = true
        letGoOfSource(p)
    }

    /**
     * The old bytes into staging, once, before the first change that keeps any of them: from the realm (the cache,
     * else the content stream), or from the earlier edit this one started from.
     */
    private suspend fun materialize(p: Pending) {
        if (p.materialized) return
        when (val from = p.source) {
            is Node -> {
                // At the path it has now: a rename since the open carried the same bytes there.
                val source = Node(from.inode, from.row.copy(path = p.path))
                val file = OpenFile(source, "write")
                try {
                    var offset = 0L
                    while (offset < source.size) {
                        val length = minOf(LinuxDriveCache.CHUNK, source.size - offset).toInt()
                        p.staged.write(offset, readRealm(file, offset, length))
                        offset += length
                    }
                } finally {
                    file.stream?.let { closeStream(it) }
                }
                check(p.staged.size == source.size) { "'${source.path}' hydrated ${p.staged.size} of ${source.size} bytes" }
            }
            is Pending -> from.lock.withLock {
                settle(from)
                materialize(from)
                var offset = 0L
                while (offset < from.staged.size) {
                    val chunk = from.staged.read(offset, LinuxDriveCache.CHUNK.toInt())
                    p.staged.write(offset, chunk)
                    offset += chunk.size
                }
            }
            else -> Unit
        }
        p.materialized = true
        letGoOfSource(p)
    }

    private fun letGoOfSource(p: Pending) {
        val source = p.source
        p.source = null
        (source as? Pending)?.let { letGo(it) }
    }

    /** One holder fewer; a finished or superseded write's bytes go with the last. */
    private fun letGo(p: Pending, released: Boolean = true) {
        val left = if (released) p.holders.decrementAndGet() else p.holders.get()
        if (left <= 0 && (p.state == State.DONE || p.state == State.SUPERSEDED)) {
            letGoOfSource(p)
            p.staged.discard()
        }
    }

    /** A write that a newer one at the same path, a delete or a rename over it replaced: its bytes go once unheld. */
    private fun supersede(p: Pending) {
        // ⚠ An upload under way is left to finish: cancelled, it may still land in the realm, unseen by the caller.
        if (p.state == State.COMMITTING) return
        p.commitJob?.cancel()
        p.state = State.SUPERSEDED
        p.result.complete(p.base)
        letGo(p, released = false)
    }

    // --- deletes --------------------------------------------------------------------------------------------

    private fun doom(path: String, isFolder: Boolean) {
        synchronized(doomed) {
            val now = System.currentTimeMillis()
            if (doomed.isEmpty) doomedSince = now
            doomed.hold(path, isFolder)
            // Quiet for the window, or at most a minute after the first: a long `rm -r` still moves in steps.
            // Cancels only a flush still waiting; one under way has taken its set (NonCancellable below).
            if (now - doomedSince < DELETE_LONGEST_HOLD_MILLIS) doomedFlush?.cancel()
            if (doomedFlush?.isActive != true && scope.isActive) {
                doomedFlush = scope.launch {
                    waits.pass(Wait.DELETE_QUIET)
                    // ⚠ Past the wait it is not cancelled by the next delete: the set it took is no longer held.
                    withContext(NonCancellable) { runCatching { flushDoomed() } }
                }
            }
        }
    }

    /** Moves every held delete to `/Trash`: a folder whole, with everything held under it. */
    private suspend fun flushDoomed() {
        if (doomed.isEmpty) return
        ops.withLock {
            // ⚠ Taken under [ops]: taken before it, a rename that put a new folder at a held path meanwhile would
            // have these carried out against the new folder's files.
            for ((path, isFolder) in doomed.takeAll()) {
                runCatching { trash(path, isFolder) }.onFailure { log("drive-mount: '$path' could not be moved to the Trash: $it") }
            }
        }
        refresh(notify = true)
        // A placement in a folder that went to the Trash is drawn at the top level now (§4.8).
        placementsNudge.trySend(Unit)
    }

    /**
     * Under [ops]: a held delete of [path] goes first, so a new file or folder there does not meet the old one. A
     * folder takes the deletes held under it along ([LinuxDriveHeldDeletes]).
     */
    private suspend fun flushDoomedAt(path: String) {
        val isFolder = doomed.takeAt(path) ?: return
        trash(path, isFolder)
    }

    /**
     * Under [ops]: [path] into `/Trash/<contentId>-<name>`. A folder goes too even when it looks empty: the listing
     * lags, so "empty" could be a folder whose new contents it does not show yet.
     */
    private suspend fun trash(path: String, isFolder: Boolean) {
        val fs = koin.fileSystem()
        ensureFolder(ExplorerLocalOps.TRASH)
        val contentId = if (isFolder) null else runCatching { fs.readEntityItem(path).contentId }.getOrNull()?.takeIf { it.isNotBlank() }
        val to = ExplorerLocalOps.trashPathFor(
            path, contentId, System.currentTimeMillis(),
            rows.filter { ExplorerLocalOps.isTrashed(it.path) }.mapTo(HashSet()) { it.path },
        )
        fs.moveFile(path, to).orThrowWrite("moveFile", "$path -> $to")
        if (isFolder) {
            // ⚠⚠ It went whole, so nothing held or hidden under it is left to do: kept, a delete held there would be
            // carried out against, and a hidden path would hide, the same-named file of whatever takes the path next
            // (`rm -rf d && mv d.new d`).
            doomed.forgetUnder(path)
            patches.removeAll { it is Patch.Remove && it.path.startsWith("$path/") }
        }
        log("drive-mount: moved '$path' to '$to'")
    }

    private suspend fun ensureFolder(path: String) {
        if (path == "/" || path.isEmpty()) return
        var prefix = ""
        for (segment in path.trim('/').split('/')) {
            prefix = "$prefix/$segment"
            if (rows.any { it.path == prefix && it.isFolder }) continue
            koin.fileSystem().createFolder(prefix).fold(
                onSuccess = {},
                onFailure = { if (it !is org.tenshu.core.file.system.AlreadyExistsError) throw IllegalStateException("createFolder $prefix: $it") },
            )
        }
    }

    private suspend fun readRow(path: String): Row? =
        try {
            koin.fileSystem().readEntityItem(path).let(::rowOf)
        } catch (e: BridgeException) {
            if (e.code == "not_found") null else throw e
        }

    // --- last served ----------------------------------------------------------------------------------------

    private fun servedAt(path: String): String? = synchronized(served) { served[path] }

    private fun served(path: String, version: String) {
        if (staging == null || version.isEmpty()) return
        val changed = synchronized(served) { served.put(path, version) != version }
        if (!changed || servedSave?.isActive == true || !scope.isActive) return
        servedSave = scope.launch {
            delay(SERVED_SAVE_MILLIS)
            saveServed()
        }
    }

    private fun saveServed() {
        val store = staging ?: return
        val copy = synchronized(served) { LinkedHashMap(served) }
        runCatching { store.saveServed(copy) }.onFailure { log("drive-mount: the served versions could not be kept: $it") }
    }

    /** What an earlier run sealed comes back as writes in progress, uploaded once the mount is up (§3.8). */
    private fun recover(store: LinuxDriveStaging) {
        synchronized(served) { served.putAll(store.loadServed()) }
        for ((staged, record) in store.recover()) {
            val p = Pending(record.path, staged, record.base, null, null, true, record.size, record.modifiedAtMillis)
            p.dirty = true
            pending.put(record.path, p)?.let { supersede(it) }
            val kept = LinuxDriveWrites.isTemporary(record.path.substringAfterLast('/'))
            log("drive-mount: '${record.path}' was written before Control stopped; ${if (kept) "kept on this device" else "uploading it"}")
        }
    }

    // --- kept on this device (F4) ------------------------------------------------------------------------

    /** The node at a realm path (`/`-rooted, `/` for the root). */
    private fun nodeAt(path: String): Node? = tree.byPath[path.trimEnd('/')]

    /**
     * What the Nautilus extension draws for [path] (a realm path, `/`-rooted): a file being written or uploaded is
     * [Residency.SYNCING]; otherwise whether it is kept and whether all its bytes are here. A folder is [Residency.KEPT]
     * or [Residency.KEEPING] when kept, else [Residency.NONE]. ⚠ Never a name, never a byte: one word per path asked.
     */
    fun statusOf(path: String): Residency {
        val t = tree
        val node = t.byPath[path.trimEnd('/')] ?: return Residency.NONE
        // Shared with this member: never kept (§4.7), only on this device or not.
        if (node.row.shared != null) {
            if (node.isFolder) return Residency.NONE
            return if (cache.holds(node.identity, node.size) == LinuxDriveCache.Holding.WHOLE) Residency.LOCAL else Residency.ONLINE
        }
        val kept = synchronized(pins) { pins.isKept(path) }
        if (node.isFolder) {
            if (!kept) return Residency.NONE
            val prefix = "${node.path}/"
            val missing = t.byInode.values.any { n ->
                !n.isFolder && n.inRealm && n.row.shared == null && n.path.startsWith(prefix) &&
                    cache.holds(n.identity, n.size) != LinuxDriveCache.Holding.WHOLE
            }
            return if (missing) Residency.KEEPING else Residency.KEPT
        }
        val p = pending[node.path]
        // Only on this device and not on its way: a temporary name, or an upload the realm refused ([hold]).
        if (p != null && p.state == State.OPEN && (p.refused != null || (!node.inRealm && LinuxDriveWrites.isTemporary(node.path.substringAfterLast('/'))))) {
            return Residency.UNSYNCED
        }
        if (!node.inRealm || (p != null && p.dirty && (p.state == State.OPEN || p.state == State.COMMITTING))) return Residency.SYNCING
        val whole = cache.holds(node.identity, node.size) == LinuxDriveCache.Holding.WHOLE
        return when {
            kept && whole -> Residency.KEPT
            kept -> Residency.KEEPING
            whole -> Residency.LOCAL
            else -> Residency.ONLINE
        }
    }

    /**
     * [statusOf]'s word, and after a comma what else the extension draws or offers by (§5.6, PL2): `placement` for a
     * member's placement folder, `read-only` under one, `shared` for a folder this account shares. ⚠ Still one field
     * per path, of the path the asker named: nothing about anything else.
     */
    fun statusWord(path: String): String {
        val word = statusOf(path).word
        val node = nodeAt(path) ?: return word
        return when {
            node.isPlacement -> "$word,placement"
            node.inPlacement -> "$word,read-only"
            node.isFolder && node.path in ownerShared -> "$word,shared"
            else -> word
        }
    }

    /** Whether [path] is a file of the personal realm, the one thing *Open in Tenshu Drive* can open. */
    fun isRealmFile(path: String): Boolean = nodeAt(path)?.let { !it.isFolder && it.inRealm && it.row.shared == null } == true

    /**
     * *Keep on this device*: each of [paths] and, for a folder, everything in it now and later, downloaded and never
     * evicted. Answers, per path, whether it exists. One request is one walk of the tree, however many paths it names.
     */
    fun keep(paths: List<String>): List<KeepOutcome> {
        var changed = false
        val found = paths.map { path ->
            val node = nodeAt(path) ?: return@map KeepOutcome.NOT_FOUND
            // No offline pin for a shared folder until a shared-realm pin exists (§4.7, §8 Q8).
            if (node.row.shared != null) return@map KeepOutcome.NOT_OFFERED
            val at = node.path.ifEmpty { "/" }
            if (synchronized(pins) { pins.pin(at) }) {
                changed = true
                log("drive-mount: keeping '$at' on this device")
            }
            KeepOutcome.KEPT
        }
        if (changed) schedulePinsSave()
        updateKept()
        keeping.trySend(Unit)
        return found
    }

    /**
     * *Free up space*: each of [paths] and everything under it are no longer kept, and their bytes leave the cache,
     * except content still open, or kept at another path. Refused ([FreeOutcome.KEPT_BY_FOLDER]) where a folder above
     * it is kept: that folder's choice wins, as the extension shows. One walk of the tree per request.
     */
    fun free(paths: List<String>): List<FreeOutcome> {
        val freeing = HashSet<String>()
        var changed = false
        val outcomes = paths.map { path ->
            val node = nodeAt(path) ?: return@map FreeOutcome.NOT_FOUND
            val at = node.path.ifEmpty { "/" }
            val keeper = synchronized(pins) { pins.keeper(at) }
            if (keeper != null && keeper != at) return@map FreeOutcome.KEPT_BY_FOLDER
            if (synchronized(pins) { pins.unpin(at) }) changed = true
            freeing += at
            FreeOutcome.FREED
        }
        if (changed) schedulePinsSave()
        updateKept()
        if (freeing.isEmpty()) return outcomes
        val stillOpen = open.values.mapTo(HashSet()) { it.node.identity }
        val kept = keptIdentities
        var freed = 0
        for (n in tree.byInode.values) {
            if (n.isFolder || !n.inRealm || !isUnderAny(n.path.ifEmpty { "/" }, freeing)) continue
            if (n.identity in kept || n.identity in stillOpen) continue
            if (cache.holds(n.identity, n.size) == LinuxDriveCache.Holding.NONE) continue
            cache.drop(n.identity)
            freed++
        }
        log("drive-mount: freed ${freeing.size} paths ($freed files)")
        return outcomes
    }

    /** [path] is one of [folders] or under one of them. */
    private fun isUnderAny(path: String, folders: Set<String>): Boolean {
        if ("/" in folders) return true
        var p = path
        while (p.isNotEmpty() && p != "/") {
            if (p in folders) return true
            p = p.substringBeforeLast('/')
        }
        return false
    }

    enum class FreeOutcome { FREED, NOT_FOUND, KEPT_BY_FOLDER }

    enum class KeepOutcome { KEPT, NOT_FOUND, NOT_OFFERED }

    /** The identities of everything kept, to [cache]: they are not evicted. */
    private fun updateKept() {
        val next = synchronized(keptLock) {
            val t = tree
            val next = synchronized(pins) {
                if (pins.all.isEmpty()) emptySet()
                else t.byInode.values.filter { !it.isFolder && it.inRealm && it.row.shared == null && pins.isKept(it.path) }
                    .mapTo(HashSet()) { it.identity }
            }
            if (next != keptIdentities) {
                keptIdentities = next
                cache.keep(next)
            }
            next
        }
        // Every new listing: kept content new to this listing (an upload that finished, say) is fetched now; what
        // failed before waits for its back-off.
        if (next.isNotEmpty()) keeping.trySend(Unit)
    }

    /**
     * Downloads each kept file the cache does not hold whole, one at a time, through the same content stream and
     * identity checks a read uses. A file that fails (its content moved on, or is not synced yet) waits
     * [KEEP_RETRY_MILLIS], doubling with each failure up to [KEEP_RETRY_MAX_MILLIS]; new content (an upload that
     * finished gives the file a new identity) is tried at once. A file freed while it downloads stops there.
     */
    private suspend fun downloadKept() {
        val t = tree
        keepFailures.keys.retainAll(keptIdentities)
        val now = System.currentTimeMillis()
        for (node in t.byInode.values) {
            if (!scope.isActive) return
            if (node.isFolder || !node.inRealm || node.identity !in keptIdentities) continue
            if ((keepFailures[node.identity]?.nextAt ?: 0L) > now) continue
            if (cache.holds(node.identity, node.size) == LinuxDriveCache.Holding.WHOLE) continue
            if (!synchronized(pins) { pins.isKept(node.path) }) continue
            val file = OpenFile(node, "keep on this device")
            try {
                var offset = 0L
                while (offset < node.size && node.identity in keptIdentities) {
                    val length = minOf(LinuxDriveCache.CHUNK, node.size - offset).toInt()
                    file.lock.withLock { cache.read(node.identity, node.size, offset, length) { o, l -> fetch(file, o, l) } }
                    offset += length
                }
                keepFailures.remove(node.identity)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val attempts = (keepFailures[node.identity]?.attempts ?: 0) + 1
                val wait = minOf(KEEP_RETRY_MILLIS shl minOf(attempts - 1, 8), KEEP_RETRY_MAX_MILLIS)
                keepFailures[node.identity] = KeepFailure(attempts, System.currentTimeMillis() + wait)
                log("drive-mount: could not download kept '${node.path}' (try $attempts, again in ${wait / 1000} s): $t")
            } finally {
                withContext(NonCancellable) { file.lock.withLock { file.stream?.let { closeStream(it) }; file.stream = null } }
            }
        }
        val next = keepFailures.values.minOfOrNull { it.nextAt } ?: return
        if (scope.isActive && keepRetry?.isActive != true) keepRetry = scope.launch {
            delay((next - System.currentTimeMillis()).coerceAtLeast(0L))
            keeping.trySend(Unit)
        }
    }

    private fun schedulePinsSave() {
        if (staging == null || pinsSave?.isActive == true || !scope.isActive) return
        pinsSave = scope.launch {
            delay(SERVED_SAVE_MILLIS)
            savePins()
        }
    }

    private fun savePins() {
        val store = staging ?: return
        val copy = synchronized(pins) { pins.all }
        runCatching { store.savePins(copy) }.onFailure { log("drive-mount: the kept paths could not be saved: $it") }
    }

    // --- helpers ------------------------------------------------------------------------------------------

    /** Answers [reply] from an IO thread: [block] answers itself, and whatever it throws first becomes the answer. */
    private fun later(reply: FuseReply, what: String, block: suspend () -> Unit) {
        if (!scope.isActive) return reply.fail(FuseErrno.EIO)
        scope.launch(start = CoroutineStart.ATOMIC) {
            try {
                block()
            } catch (e: FuseException) {
                reply.fail(e.errno)
            } catch (e: BridgeException) {
                log("drive-mount: $what failed: ${e.message}")
                reply.fail(LinuxDriveWrites.errnoOf(e.code))
            } catch (t: Throwable) {
                log("drive-mount: $what failed: $t")
                reply.fail(FuseErrno.EIO)
            }
        }
    }

    private fun folderOf(inode: Long): Node {
        val node = if (inode == ROOT) rootNode() else tree.byInode[inode] ?: throw FuseException(FuseErrno.ENOENT, "$inode")
        if (!node.isFolder) throw FuseException(FuseErrno.ENOTDIR, node.path)
        return node
    }

    private fun childOf(parent: Long, name: String): Node {
        val t = tree
        val inode = t.children[parent]?.get(name) ?: throw FuseException(FuseErrno.ENOENT, name)
        return t.byInode.getValue(inode)
    }

    /** Under [treeLock]: the writes in progress and the served versions at or under [from] follow it to [to]. */
    private fun movePaths(from: String, to: String) {
        for ((path, p) in pending.entries.toList()) {
            val now = LinuxDriveWrites.moved(path, from, to) ?: continue
            pending.remove(path, p)
            p.path = now
            pending[now] = p
        }
        synchronized(served) {
            for (path in served.keys.toList()) LinuxDriveWrites.moved(path, from, to)?.let { served[it] = served.remove(path)!! }
        }
        synchronized(pins) { pins.move(from, to) }
        schedulePinsSave()
        // A delete held under a folder that moves is carried out where the folder went.
        doomed.move(from, to)
    }

    /** The kernel keeps the inode across a rename, so the new path gets it, and everything under a folder follows. */
    private fun carryInodes(from: String, to: String, folder: Boolean) {
        val f = from.trimStart('/')
        val t = to.trimStart('/')
        for (key in inodes.keys.toList()) {
            val kind = key.take(2)
            val path = key.substring(2)
            val moved = when {
                path == f && (kind == "F:") != folder -> t
                folder && path.startsWith("$f/") -> t + path.substring(f.length)
                else -> continue
            }
            inodes.remove(key)?.let { inodes["$kind$moved"] = it }
        }
    }

    // --- fetching -----------------------------------------------------------------------------------------

    /** Exactly [length] bytes at [offset] of [file], from the content stream, or from the local copy if it has none. */
    private suspend fun fetch(file: OpenFile, offset: Long, length: Int): ByteArray {
        val node = file.node
        file.local?.let { return it.copyOfRange(offset.toInt(), offset.toInt() + length) }
        val client = koin.get<TenshuClient>()
        val stream = file.stream ?: openStream(client, file)
        if (stream == null) {
            // No stream: the bytes are only local (not synced yet), so they are already on this machine. They can only be
            // read whole, so a file too large to hold is refused rather than run Control out of memory.
            check(node.size <= LOCAL_READ_LIMIT) { "'${node.path}' is only on this machine and too large to serve whole" }
            val bytes = client.fileService.defaultFileSystem.let { fs ->
                bracketed(fs, node) { fs.readBytes(node.path) }
            }
            check(bytes.size.toLong() == node.size) { "'${node.path}' read ${bytes.size} bytes, listed ${node.size}" }
            file.local = bytes
            return bytes.copyOfRange(offset.toInt(), offset.toInt() + length)
        }
        val out = ByteArray(length)
        var filled = 0
        while (filled < length) {
            val read = client.syncService.readContentRange(stream, offset + filled, length - filled)
                .fold(onSuccess = { it.getOrNull() }, onFailure = { null })
            check(read != null && read.isNotEmpty()) { "content read failed at byte ${offset + filled}" }
            read.copyInto(out, filled)
            filled += read.size
        }
        if (!file.logged) {
            file.logged = true
            log("drive-mount: fetching '${node.path}' for ${file.caller}")
        }
        return out
    }

    /**
     * Opens the content stream of [file]'s path. ⚠ The stream is opened by path, so it serves whatever the realm
     * holds there **now**: if that is no longer the content the file was opened at, its bytes would be kept under the
     * old identity. So the row is checked first, and a file whose content moved on fails its read; the program opens
     * it again and gets the new one.
     */
    private suspend fun openStream(client: TenshuClient, file: OpenFile): String? {
        val node = file.node
        val now = tree.byInode[node.inode]
        if (now == null || now.identity != node.identity) throw IllegalStateException("'${node.path}' changed since it was opened")
        node.row.shared?.let { return openSharedStream(client, file, it) }
        val fs = client.fileService.defaultFileSystem
        val opening = bracketed(fs, node) {
            client.syncService.openContentStream(File.ID, node.path, File.Data.id)
                .fold(onSuccess = { it }, onFailure = { throw IllegalStateException("'${node.path}' could not be opened: $it") })
        } ?: return null
        val handle = opening.handle.get()
        if (opening.totalSize.get() != node.size) {
            closeStream(handle)
            throw IllegalStateException("'${node.path}' opened ${opening.totalSize.get()} bytes, listed ${node.size}")
        }
        file.stream = handle
        return handle
    }

    /**
     * Runs [open], which serves whatever the realm holds at [node]'s path **now**, between two fresh reads of that
     * row. The listing can lag the replica, so it cannot say what [open] got; the row read on both sides can, because
     * a content id is minted anew on every overwrite: the same identity before and after means [open] got that content.
     * Otherwise its bytes would be kept under [node]'s identity and served for every file with it.
     */
    private suspend fun <T> bracketed(fs: org.tenshu.core.file.system.FileSystem, node: Node, open: suspend () -> T): T {
        fun moved(): Nothing = throw IllegalStateException("'${node.path}' changed since it was opened")
        if (identityOf(fs.readEntityItem(node.path)) != node.identity) moved()
        val result = open()
        if (identityOf(fs.readEntityItem(node.path)) != node.identity) {
            (result as? org.tenshu.sync.ContentStreamHandle)?.let { closeStream(it.handle.get()) }
            moved()
        }
        return result
    }

    /**
     * [openStream] for a shared file: by the realm's file id, which keeps its id across an owner's overwrite, so the
     * same bracket applies, with the row's content read from its folder's listing on both sides. ⚠ Never a whole-file
     * fallback: a shared file is not on this machine until its content is fetched.
     */
    private suspend fun openSharedStream(client: TenshuClient, file: OpenFile, shared: SharedSource): String {
        val node = file.node
        val fs = client.fileService.defaultFileSystem
        suspend fun identityNow(): String? = fs.listSharedFolder(shared.realmId, shared.parentFileId).fold(
            onSuccess = { list -> list.toList().mapNotNull(SharedFileRow::of).firstOrNull { it.fileId == shared.fileId } },
            onFailure = { throw IllegalStateException("'${node.path}' could not be listed: $it") },
        )?.let { LinuxDrivePlacements.identityOf(shared.realmId, it) }
        fun moved(): Nothing = throw IllegalStateException("'${node.path}' changed since it was opened")
        if (identityNow() != node.identity) moved()
        val opening = client.syncService.openContentStream(
            SharedFile.ID, SharedFile.compositeKey(shared.realmId, shared.fileId), SharedFile.DATA_PROPERTY_ID,
        ).fold(onSuccess = { it }, onFailure = { throw IllegalStateException("'${node.path}' could not be opened: $it") })
        val handle = opening.handle.get()
        if (identityNow() != node.identity) {
            closeStream(handle)
            moved()
        }
        if (opening.totalSize.get() != node.size) {
            closeStream(handle)
            throw IllegalStateException("'${node.path}' opened ${opening.totalSize.get()} bytes, listed ${node.size}")
        }
        file.stream = handle
        return handle
    }

    /**
     * The stored thumbnail of a shared file the realm holds (PL1c): the large class where there is one, as the
     * personal path asks for, else the largest there is. Null for none; a failed read throws, so it is asked again.
     */
    private suspend fun sharedStill(shared: SharedSource): ByteArray? {
        val wanted = listOf(GetStoredThumbnail.CLASS_LARGE, GetStoredThumbnail.CLASS_XLARGE, GetStoredThumbnail.CLASS_LIST)
            .firstOrNull { it in shared.thumbnails } ?: return null
        return koin.fileSystem().readSharedThumbnail(shared.realmId, shared.fileId, wanted).fold(
            onSuccess = { (it as? TByteArray)?.get() },
            onFailure = { throw IllegalStateException("thumbnail '$wanted' of a shared file could not be read: $it") },
        )
    }

    private suspend fun closeStream(stream: String) {
        runCatching { koin.get<TenshuClient>().syncService.closeContentStream(stream) }
    }

    // --- the listing ------------------------------------------------------------------------------------

    private suspend fun listOnce(): List<Row>? =
        koin.fileSystem().root.files.traverse().select { itemProjection() }.flow().first().fold(
            onSuccess = { list -> sortedRows(list.toList().map { rowOf(ProjectedFile(it)) }) },
            onFailure = { log("drive-mount: listing failed: $it"); null },
        )

    /**
     * The listing a start builds from, asked again when it stays unanswered: a listing asked a second time has been
     * seen to answer where the first never did (§15.2), and a start must not wait for one without end.
     */
    private suspend fun firstListing(): List<Row>? {
        for (millis in FIRST_LISTING_MILLIS) {
            val answer = withTimeoutOrNull(millis) { Result.success(listOnce()) }
            if (answer != null) return answer.getOrNull()
            log("drive-mount: no first listing within $millis ms")
        }
        return null
    }

    private suspend fun watch() {
        while (scope.isActive) {
            runCatching {
                koin.fileSystem().root.files.traverse().select { itemProjection() }.flow().collect { result ->
                    result.fold(
                        onSuccess = { list ->
                            rows = sortedRows(list.toList().map { rowOf(ProjectedFile(it)) })
                            refresh(notify = true)
                            retryHeld(listed = true)
                        },
                        onFailure = { log("drive-mount: listing failed: $it") },
                    )
                }
            }.onFailure {
                if (it is CancellationException) throw it
                log("drive-mount: listing stopped ($it); retrying")
            }
            delay(5_000)
        }
    }

    /**
     * The member's placements, read again every [PLACEMENT_POLL_MILLIS] and at each nudge. ⚠ Nothing pushes a change:
     * a placement arrives by sync into a row no listing observes, and a shared realm is read through ops, not the
     * listing, so this polls, as Drive's own Files view does (§9.2).
     */
    private suspend fun watchPlacements() {
        while (scope.isActive) {
            withTimeoutOrNull(PLACEMENT_POLL_MILLIS) { placementsNudge.receive() }
            // Nothing pushes a change of the plan either: asked on the same beat, and it uploads only if there is room.
            retryHeld(listed = false)
            runCatching { readPlacements() }.onFailure {
                if (it is CancellationException) throw it
                log("drive-mount: placements could not be read: $it")
            }
        }
    }

    /**
     * The member's placements and their realms' trees, into [sharedRows] (§4.1's rule, [LinuxDrivePlacements.shown]).
     * ⚠ A read that fails changes nothing: guessing "not a member" or "not ended" from an error would hide a share or
     * show one whose access is gone, so what was drawn stays until a read succeeds. A realm whose tree cannot be
     * read keeps its last rows, moved to where its placement is now.
     */
    private suspend fun readPlacements() {
        val previous = placements
        val read = LinuxDrivePlacements.read(
            koin.get<TenshuClient>(),
            personal = rows.associate { it.path to it.isFolder },
            previous = previous,
            drawnAtMillis = startedAt,
            log = { log("drive-mount: $it") },
        ) { p, path -> if (clashesLogged.add("${p.realmId}\n$path")) log("drive-mount: the shared folder at '$path' is not drawn: a file of yours is there") }
        val all = read.rows
        val changed = all != sharedRows || read.ownerShared != ownerShared
        placements = read
        ownerShared = read.ownerShared
        if (!changed) return
        sharedRows = all
        refresh(notify = mount != null)
    }

    /**
     * The tree again from the latest listing, the [patches] not shown by it yet, and the files only being written
     * here. With [notify], the kernel is told what changed; ⚠ never with a change it asked for still unanswered
     * (see the class comment), and never under [treeLock].
     */
    private fun refresh(notify: Boolean) {
        val notes = synchronized(treeLock) {
            val listed = if (notify) listing().also { notifiedRows = it } else notifiedRows
            val now = System.currentTimeMillis()
            val byPath = listed.associateBy { it.path }
            patches.removeAll { it.until < now || shownBy(it, byPath) }
            apply(build(overlay(listed)), notify)
        }
        updateKept()
        val m = mount ?: return
        for (note in notes) note(m)
    }

    /**
     * Whether the listing shows [patch] on its own. A listing names every folder above each row, so a path it does
     * not name has nothing under it either.
     */
    private fun shownBy(patch: Patch, listed: Map<String, Row>): Boolean = when (patch) {
        is Patch.Move -> patch.from !in listed && patch.moved.all { it.path in listed }
        is Patch.Remove -> patch.path !in listed
        is Patch.Put -> listed[patch.row.path]?.let { it.isFolder == patch.row.isFolder && it.version == patch.row.version } == true
    }

    /**
     * The realm listing with the member's placements beside it (PL2), checked against this listing rather than the
     * one the placements were last read against ([LinuxDrivePlacements.beside]).
     */
    private fun listing(): List<Row> {
        val shared = sharedRows
        if (shared.isEmpty()) return rows
        val personal = rows
        return sortedRows(personal + LinuxDrivePlacements.beside(personal, shared))
    }

    private fun overlay(listed: List<Row>): List<Row> {
        val all = listed.associateByTo(LinkedHashMap()) { it.path }
        for (patch in patches) {
            when (patch) {
                is Patch.Move -> {
                    val row = all.remove(patch.from)
                    if (row != null) {
                        all[patch.to] = row.copy(path = patch.to)
                        if (row.isFolder) {
                            val under = all.keys.filter { it.startsWith("${patch.from}/") }
                            for (path in under) all.remove(path)?.let { all[patch.to + path.substring(patch.from.length)] = it.copy(path = patch.to + path.substring(patch.from.length)) }
                        }
                    }
                    for (moved in patch.moved) all.putIfAbsent(moved.path, moved)
                }
                is Patch.Remove -> {
                    val row = all.remove(patch.path) ?: continue
                    if (row.isFolder) all.keys.removeAll { it.startsWith("${patch.path}/") }
                }
                is Patch.Put -> all[patch.row.path] = patch.row
            }
        }
        // A file only being written here: no bytes in the realm yet, so no identity the cache could mix up.
        for (p in pending.values) {
            if (p.state == State.DONE || p.state == State.SUPERSEDED || all.containsKey(p.path)) continue
            all[p.path] = Row(p.path, false, p.size, p.modifiedAtMillis, "staged:${p.staged.id}", "", null)
        }
        return sortedRows(all.values.toList())
    }

    /**
     * Swaps in [next], forgets cached content no row names any more, and answers the kernel notifications that say
     * what changed: run with [notify], after [treeLock] is let go.
     */
    private fun apply(next: Tree, notify: Boolean): List<(LinuxDriveKernel.Mounted) -> Unit> {
        val before = tree
        tree = next
        val notes = ArrayList<(LinuxDriveKernel.Mounted) -> Unit>()
        var gone = 0
        var came = 0
        var changed = 0
        for ((parent, names) in before.children) {
            val now = next.children[parent].orEmpty()
            for ((name, inode) in names) if (now[name] != inode) {
                notes += { m -> m.notifyDelete(parent, inode, name) }
                gone++
            }
        }
        for ((parent, names) in next.children) {
            val was = before.children[parent].orEmpty()
            for ((name, _) in names) if (name !in was) {
                notes += { m -> m.invalidateEntry(parent, name) }
                came++
            }
        }
        for ((inode, node) in next.byInode) {
            val old = before.byInode[inode] ?: continue
            if (old.identity != node.identity || old.size != node.size || old.modifiedAtMillis != node.modifiedAtMillis) {
                notes += { m -> m.invalidateInode(inode) }
                changed++
                forgetThumbnail(old)
            }
        }
        for ((inode, old) in before.byInode) if (inode !in next.byInode) forgetThumbnail(old)
        // Content still open keeps its chunks until its last open is released.
        val stillOpen = open.values.mapTo(HashSet()) { it.node.identity }
        for (identity in before.identities) if (identity !in next.identities) {
            if (identity in stillOpen) dropWhenClosed.add(identity) else cache.drop(identity)
        }
        if (notify && gone + came + changed > 0) log("drive-mount: listing changed: $gone gone, $came new, $changed changed")
        return if (notify) notes else emptyList()
    }

    /**
     * Files that left the realm while Control was not running kept their entries, since only a change Control sees
     * forgets them: at each start, every entry under the mount that names no file of the realm now is deleted (§7 (a)).
     */
    private fun pruneThumbnails(thumbnails: LinuxThumbnails) {
        val t = tree
        val current = t.byInode.values.filterTo(HashSet()) { !it.isFolder }.mapTo(HashSet()) {
            LinuxThumbnails.uriOf(mountPoint.resolve(it.path.trimStart('/')))
        }
        runCatching { thumbnails.removeUnder(mountPoint) { it in current } }
            .onSuccess { if (it > 0) log("drive-mount: deleted $it thumbnails of files no longer in the realm") }
            .onFailure { log("drive-mount: thumbnails could not be pruned: $it") }
    }

    /** A picture of a file that went or changed is no use, and is plaintext in a user folder (§7 (a)). */
    private fun forgetThumbnail(node: Node) {
        if (node.isFolder || thumbnails == null) return
        thumbnailed.remove(node.inode)
        thumbnails.remove(mountPoint.resolve(node.path.trimStart('/')))
    }

    /** [rows] parents first. */
    private fun build(rows: List<Row>): Tree {
        val byInode = HashMap<Long, Node>()
        val children = HashMap<Long, MutableMap<String, Long>>()
        byInode[ROOT] = rootNode()
        children[ROOT] = HashMap()
        for (row in rows) {
            val path = row.path.trimStart('/')
            if (path.isEmpty()) continue
            val parentPath = path.substringBeforeLast('/', "")
            val parent = inodes["D:$parentPath"]?.takeIf { children.containsKey(it) } ?: continue
            val inode = inodes.computeIfAbsent((if (row.isFolder) "D:" else "F:") + path) { nextInode.getAndIncrement() }
            byInode[inode] = Node(inode, if (row.isFolder) row.copy(size = 0) else row)
            if (row.isFolder) children.getOrPut(inode) { HashMap() }
            children.getValue(parent)[path.substringAfterLast('/')] = inode
        }
        return Tree(byInode, children)
    }

    private fun rootNode() = Node(ROOT, Row("", true, 0, startedAt, "", "", null))

    private fun describe(caller: FuseCaller): String {
        // ⚠ The kernel names the calling thread; its process is the Tgid (§9.3).
        val pid = caller.processId() ?: caller.pid
        val name = runCatching { java.io.File("/proc/$pid/comm").readText().trim() }.getOrDefault("?")
        return "$name[$pid]"
    }

    /** The words the extension's socket answers with (§5.6): what an emblem shows, nothing more. */
    enum class Residency(val word: String) {
        NONE("none"),
        ONLINE("online"),
        LOCAL("local"),
        KEEPING("keeping"),
        KEPT("kept"),
        SYNCING("syncing"),
        UNSYNCED("unsynced"),
    }

    companion object {
        private const val ROOT = 1L

        /** Stored stills fetched at once while a folder opens: each is one small read, from the relay if not local. */
        private const val THUMBNAIL_CONCURRENCY = 8

        /** Deletes wait for [Wait.DELETE_QUIET] with nothing new, and never longer than this after the first. */
        private const val DELETE_LONGEST_HOLD_MILLIS = 60_000L

        /** How long a change made here is laid over listings that do not show it yet. */
        private const val PATCH_MILLIS = 120_000L

        /** How often the member's placements and their trees are read again with nothing nudging (PL2; Drive's 30 s). */
        private const val PLACEMENT_POLL_MILLIS = 30_000L

        /** How long a start waits for its first listing, try by try: a large realm's listing takes its time. */
        private val FIRST_LISTING_MILLIS = listOf(5_000L, 30_000L, 120_000L)

        /** How long a stop waits for the held deletes and the finished writes. */
        private const val STOP_WAIT_MILLIS = 10_000L

        /** A kept file that failed to download is tried again after this, if no listing came first. */
        private const val KEEP_RETRY_MILLIS = 30_000L
        private const val KEEP_RETRY_MAX_MILLIS = 30 * 60_000L

        private const val SERVED_LIMIT = 20_000
        private const val SERVED_SAVE_MILLIS = 5_000L

        private fun patchDeadline() = System.currentTimeMillis() + PATCH_MILLIS

        private fun versionOf(node: Node) = "${node.identity}\n${node.size}\n${node.modifiedAtMillis}"

        private fun sortedRows(rows: List<Row>) = rows.sortedBy { it.path.count { c -> c == '/' } }

        private fun rowOf(file: ProjectedFile) = Row(
            path = file.path,
            isFolder = file.isFolder,
            size = if (file.isFolder) 0 else file.size,
            modifiedAtMillis = file.modifiedAtMillis ?: file.createdAtMillis ?: 0L,
            identity = identityOf(file),
            version = file.contentVersion,
            contentId = file.contentId,
        )

        /**
         * A thumbnailer, by the program name [programOf] gives: `gdk-pixbuf-thumbnailer`, `totem-video-thumbnailer`,
         * `evince-thumbnailer`, `ffmpegthumbnailer` and the like.
         */
        internal fun isThumbnailer(program: String): Boolean = program.contains("thumbnail", ignoreCase = true)

        /**
         * The name of the program [caller] runs: the last part of its first argument. ⚠ Not `/proc/<pid>/comm`, which
         * the kernel cuts to 15 characters (`gdk-pixbuf-thum`, `totem-video-thu`, measured), too short to tell a
         * thumbnailer by.
         */
        private fun programOf(caller: FuseCaller): String {
            val pid = caller.processId() ?: caller.pid
            return runCatching {
                String(Files.readAllBytes(Path.of("/proc/$pid/cmdline")), Charsets.UTF_8).substringBefore('\u0000').substringAfterLast('/')
            }.getOrDefault("")
        }

        /** The largest file served from a whole local read (one not synced yet): it is held in the heap while open. */
        private const val LOCAL_READ_LIMIT = 256L shl 20

        /**
         * The cache's key for a row's bytes. A content hash or content id names the bytes wherever they are; a row with
         * neither (older rows) gets its path, size and version, which only mean something together.
         * ⚠ Rows from before content addressing carry an **empty** content id: "" would be one identity shared by every
         * such row, so a blank hash or id counts as none.
         */
        internal fun identityOf(row: ProjectedFile): String {
            if (row.isFolder) return ""
            row.contentHash?.takeIf { it.isNotBlank() }?.let { return "hash:$it" }
            row.contentId?.takeIf { it.isNotBlank() }?.let { return "id:$it" }
            return "path:${row.path}\n${row.size}\n${row.contentVersion}"
        }
    }
}
