package app.tenshu.control.bridge

import org.koin.core.Koin
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.common.proxy.BridgeException
import org.tenshu.core.file.fileCategoryForName
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.file.shared.SharedFileRow
import org.tenshu.core.file.system.listSharedFolder
import org.tenshu.core.file.system.readSharedThumbnail
import org.tenshu.core.fold
import org.tenshu.core.TByteArray
import org.tenshu.file.client.fileService
import org.tenshu.sync.client.syncService
import org.tenshu.sync.closeContentStream
import org.tenshu.sync.openContentStream
import org.tenshu.sync.placeSharedRealm
import org.tenshu.sync.readContentRange
import java.io.OutputStream

/**
 * What a member's placements need from the realm, for Finder (`drive-shared-placements.md` PL3). A seam so the File
 * Provider's shared half is tested without a second account; [ClientSharedRealmAccess] is the real one.
 */
internal interface SharedRealmAccess {
    /** [LinuxDrivePlacements.read]: throws when the placements cannot be read, so the caller keeps what it had. */
    suspend fun read(personal: Map<String, Boolean>, previous: LinuxDrivePlacements.Snapshot): LinuxDrivePlacements.Snapshot

    /** `placeSharedRealm`: a new place for the placement of [realmId], or none (un-filed) for a null [parentPath]. */
    suspend fun place(realmId: String, parentPath: String?, name: String?)

    /**
     * The bytes of the shared file [row] into [sink], checked to be the content [row] lists: the realm's content id moves
     * on every overwrite, so a different one before or after the copy means the copy is not [row]'s (`unavailable`).
     */
    suspend fun copy(row: LinuxDriveMount.Row, sink: OutputStream, isCancelled: () -> Boolean): Long

    /**
     * Bytes `[offset, end)` of the shared file [row], handed to [deliver] in pieces of at most [chunk] bytes, checked as
     * [copy] is; and the stream must be [row]'s size, which is what the caller has already promised (`unavailable`).
     */
    suspend fun readRange(row: LinuxDriveMount.Row, offset: Long, end: Long, chunk: Int, deliver: (Long, ByteArray) -> Unit)

    /** The stored thumbnail of the shared file [row] that best answers a [maxEdge]-pixel request; null for none. */
    suspend fun thumbnail(row: LinuxDriveMount.Row, maxEdge: Int): ByteArray?
}

/**
 * A member's placements as the File Provider shows them (PL3): the realm's rows beside the personal listing, in the same
 * path space, so [FileProviderIds] mints and moves their identifiers as it does for personal items.
 *
 * Read-only below a placement (P-D4). The placement itself is moved and renamed through `placeSharedRealm` (§4.5), and
 * deleting it un-files it (P-D5). Every call runs under [FileProviderBridgeState.exclusive], like the identifiers.
 */
internal class FileProviderShared(
    private val access: SharedRealmAccess?,
    private val log: (String) -> Unit = ::println,
    private val now: () -> Long = System::currentTimeMillis,
    /** How its log lines start: `fileprovider` for Finder, `explorer` for Explorer (PL4). */
    private val label: String = "fileprovider",
) {
    private val createdAt = now()


    /** The last successful read, as read: kept whole when a later read fails. */
    private var read: LinuxDrivePlacements.Snapshot = LinuxDrivePlacements.Snapshot.EMPTY
    private var readOnce = false

    /** The rows drawn now: [read] beside the personal listing last seen ([LinuxDrivePlacements.beside]). */
    // Volatile: `readContents` and its twins resolve outside the lock (a stale answer fails their identity check).
    @Volatile private var drawn: Map<String, LinuxDriveMount.Row> = emptyMap()

    @Volatile private var children: Map<String, List<LinuxDriveMount.Row>> = emptyMap()
    private var personal: Map<String, Boolean> = emptyMap()

    /** The owner's shared folders, by path (§4.8): marked so Finder shows them shared. */
    @Volatile var ownerShared: Set<String> = emptySet()
        private set

    /** Every drawn shared row. */
    val rows: Collection<LinuxDriveMount.Row> get() = drawn.values

    /**
     * Reads the placements again against [personal] (path to is-folder). ⚠ A read that fails keeps the last one, laid
     * against the new listing: never a share hidden, or one shown whose access has gone, on a guess.
     */
    suspend fun refresh(personal: Map<String, Boolean>) {
        val source = access ?: return
        try {
            read = source.read(personal, read)
            readOnce = true
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (t: Throwable) {
            log("$label: placements could not be read, the last read stays: $t")
        }
        lay(personal)
    }

    /**
     * Whether every drawn placement has been read: what the change feed waits for, or it would report the shares
     * that were not as deleted. ⚠ Bounded by [SETTLE_LIMIT_MILLIS] from the start, so a realm that cannot be listed
     * at all does not hold the feed for good: it is drawn empty instead.
     */
    fun settled(): Boolean =
        access == null || (readOnce && read.unread.isEmpty()) || now() - createdAt > SETTLE_LIMIT_MILLIS

    /**
     * Whether what is drawn of [realmId] cannot be trusted to be complete: no read has succeeded yet, or its tree could
     * not be listed and there was nothing earlier to keep. Explorer then leaves its placeholders alone (PL4).
     */
    fun isUnread(realmId: String): Boolean = access != null && (!readOnce || realmId in read.unread)

    /** [refresh], once, for a request that comes before the first listing of the working set. */
    suspend fun refreshIfNeverRead(personal: suspend () -> Map<String, Boolean>) {
        if (!readOnce && access != null) refresh(personal())
    }

    private fun lay(personal: Map<String, Boolean> = this.personal) {
        this.personal = personal
        val laid = LinuxDrivePlacements.beside(personal, read.rows)
        drawn = laid.associateBy { it.path }
        children = laid.groupBy { parentOf(it.path) }
        ownerShared = read.ownerShared
    }

    /** The shared row at [path], or null for a personal path. */
    fun at(path: String): LinuxDriveMount.Row? = drawn[FileProviderIds.normalise(path)]

    /** The shared rows directly in the folder at [path]: a realm's children, or the placements filed in a personal folder. */
    fun childrenOf(path: String): List<LinuxDriveMount.Row> = children[FileProviderIds.normalise(path)].orEmpty()

    /** Throws `read_only` when [path] is a shared item or inside one: nothing may be written there (P-D4). */
    fun refuseWriteAt(path: String, what: String) {
        if (at(path) != null) throw readOnly("$what: '$path' is in a folder shared with you")
    }

    /** A personal item may not take a placement's path (§8 Q1): `already_exists`, as for any taken name. */
    fun refuseTaken(path: String) {
        if (at(path) != null) throw BridgeException("already_exists", "'$path' is a folder shared with you")
    }

    /**
     * Moves or renames the placement at [from] to [to], through `placeSharedRealm`. Only the placement folder itself
     * moves; [to] must not be inside a placement, a folder this account shares, or the Trash, and must be free
     * ([personalTaken] answers for the personal listing).
     */
    suspend fun move(from: String, to: String, personalTaken: Boolean, ids: FileProviderIds): LinuxDriveMount.Row {
        val row = at(from) ?: throw BridgeException("not_found", "no shared folder at '$from'")
        val source = row.shared!!
        if (!source.root) throw readOnly("move: '$from' is in a folder shared with you")
        val parent = parentOf(to)
        if (at(parent) != null) throw readOnly("move: '$parent' is a folder shared with you")
        // The listing last seen may predate the destination (a folder made a moment ago): it exists, or Control
        // would have refused.
        val laidAgainst = if (parent == FileProviderIds.ROOT_PATH) personal else personal + (parent to true)
        if (ExplorerLocalOps.isTrashed(to) || LinuxDrivePlacements.rootOf(to, ownerShared) != null) {
            throw notPermitted("a folder shared with you cannot go to '$to'")
        }
        if (personalTaken || at(to) != null) throw BridgeException("already_exists", "'$to' is taken")
        (access ?: throw BridgeException("unavailable", "no shared realms here")).place(source.realmId, parent, to.substringAfterLast('/'))
        ids.moved(from, to)
        // The last read moves with it, so a failed read before the next one does not put it back.
        read = LinuxDrivePlacements.Snapshot(
            read.byRealm.mapValues { (realm, rows) ->
                if (realm != source.realmId) rows else rows.map { r -> r.copy(path = LinuxDriveWrites.moved(r.path, from, to) ?: r.path) }
            },
            read.ownerShared,
            read.unread,
        )
        lay(laidAgainst)
        return at(to) ?: throw BridgeException("unavailable", "'$to' is not drawn yet")
    }

    /** Deletes the placement at [path]: un-files it (P-D5). The share stays in Drive's *Shared with me*. */
    suspend fun unplace(path: String, ids: FileProviderIds) {
        val row = at(path) ?: throw BridgeException("not_found", "no shared folder at '$path'")
        val source = row.shared!!
        if (!source.root) throw readOnly("delete: '$path' is in a folder shared with you")
        (access ?: throw BridgeException("unavailable", "no shared realms here")).place(source.realmId, null, null)
        ids.removed(path)
        read = LinuxDrivePlacements.Snapshot(read.byRealm - source.realmId, read.ownerShared, read.unread - source.realmId)
        lay()
    }

    /** A shared row as a bridge item, with its [BridgeFileItem.access]. */
    fun item(row: LinuxDriveMount.Row, ids: FileProviderIds): BridgeFileItem = BridgeFileItem(
        id = ids.idFor(row.path),
        parentId = ids.idFor(parentOf(row.path)),
        name = row.path.substringAfterLast('/'),
        isFolder = row.isFolder,
        size = if (row.isFolder) 0L else row.size,
        createdAtMillis = row.modifiedAtMillis,
        modifiedAtMillis = row.modifiedAtMillis,
        category = if (row.isFolder) null else categoryCode(fileCategoryForName(row.path.substringAfterLast('/'))),
        // The realm's content id moves on every overwrite; a row without one (before content addressing) falls back
        // to the cache key, which carries its size and date.
        contentVersion = if (row.isFolder) "" else row.contentId ?: row.identity,
        path = row.path,
        access = if (row.shared!!.root) BridgeFileItem.ACCESS_PLACEMENT else BridgeFileItem.ACCESS_READ_ONLY,
    )

    /** [ACCESS_SHARED][BridgeFileItem.ACCESS_SHARED] for a folder this account shares, else null. */
    fun accessOfPersonal(path: String): String? =
        if (FileProviderIds.normalise(path) in ownerShared) BridgeFileItem.ACCESS_SHARED else null

    suspend fun copy(row: LinuxDriveMount.Row, sink: OutputStream, isCancelled: () -> Boolean): Long =
        (access ?: throw BridgeException("unavailable", "no shared realms here")).copy(row, sink, isCancelled)

    suspend fun thumbnail(row: LinuxDriveMount.Row, maxEdge: Int): ByteArray? =
        if (row.isFolder) null else (access ?: return null).thumbnail(row, maxEdge)

    companion object {
        /** How long after the start the change feed waits for every placement to be read (see [settled]). */
        const val SETTLE_LIMIT_MILLIS = 2 * 60_000L

        fun parentOf(path: String): String = path.substringBeforeLast('/').ifEmpty { FileProviderIds.ROOT_PATH }

        fun readOnly(message: String) = BridgeException("read_only", message)

        fun notPermitted(message: String) = BridgeException("not_permitted", message)
    }
}

/** [SharedRealmAccess] over the in-process client. */
internal class ClientSharedRealmAccess(
    private val koin: Koin,
    private val log: (String) -> Unit = ::println,
    private val label: String = "fileprovider",
) : SharedRealmAccess {
    private val client get() = koin.get<TenshuClient>()

    /**
     * ⚠ The date of rows the realm gives none (a placement's own folder, undated files): fixed, because it is part of
     * every item's version, and a fresh one per read would report every placement changed on every feed walk.
     */
    private val drawnAtMillis = System.currentTimeMillis()

    override suspend fun read(personal: Map<String, Boolean>, previous: LinuxDrivePlacements.Snapshot) =
        LinuxDrivePlacements.read(client, personal, previous, drawnAtMillis, log = { log("$label: $it") })

    override suspend fun place(realmId: String, parentPath: String?, name: String?) {
        client.syncService.placeSharedRealm(realmId, parentPath = parentPath, name = name).fold(
            onSuccess = {},
            // Every failure is a refusal here, never a retry: the file managers do not word Control's typed refusals
            // (`drive-shared-placements.md` §16), and an older Control's are untyped.
            onFailure = { throw FileProviderShared.notPermitted("placeSharedRealm: $it") },
        )
    }

    override suspend fun copy(row: LinuxDriveMount.Row, sink: OutputStream, isCancelled: () -> Boolean): Long =
        withStream(row) { totalSize, read -> copyRanges(totalSize, sink, isCancelled = isCancelled, readRange = read) }

    override suspend fun readRange(row: LinuxDriveMount.Row, offset: Long, end: Long, chunk: Int, deliver: (Long, ByteArray) -> Unit) {
        withStream(row) { totalSize, read ->
            if (totalSize != row.size) throw BridgeException("unavailable", "'${row.path}' is $totalSize bytes, ${row.size} expected")
            var at = offset
            while (at < end) {
                val piece = ByteArray(minOf(chunk.toLong(), end - at).toInt())
                var filled = 0
                while (filled < piece.size) {
                    val got = read(at + filled, piece.size - filled)
                    if (got == null || got.isEmpty()) throw BridgeException("unavailable", "'${row.path}' read failed at byte ${at + filled}")
                    got.copyInto(piece, filled)
                    filled += got.size
                }
                deliver(at, piece)
                at += piece.size
            }
        }
    }

    /**
     * Opens the shared file [row]'s content stream and runs [body] with its size and a range reader. ⚠ Bracketed by
     * two listings of its folder: the realm's content id moves on every overwrite, so a different one before or after
     * the open means the stream is not [row]'s.
     */
    private suspend fun <T> withStream(
        row: LinuxDriveMount.Row,
        body: suspend (totalSize: Long, read: suspend (offset: Long, length: Int) -> ByteArray?) -> T,
    ): T {
        val source = row.shared!!
        val fs = client.fileService.defaultFileSystem
        suspend fun identityNow(): String? = fs.listSharedFolder(source.realmId, source.parentFileId).fold(
            onSuccess = { list -> list.toList().mapNotNull(SharedFileRow::of).firstOrNull { it.fileId == source.fileId } },
            onFailure = { throw BridgeException("unavailable", "'${row.path}' could not be listed: $it") },
        )?.let { LinuxDrivePlacements.identityOf(source.realmId, it) }
        fun moved(): Nothing = throw BridgeException("unavailable", "'${row.path}' changed while it was being read")
        if (identityNow() != row.identity) moved()
        val opening = client.syncService.openContentStream(
            SharedFile.ID, SharedFile.compositeKey(source.realmId, source.fileId), SharedFile.DATA_PROPERTY_ID,
        ).fold(onSuccess = { it }, onFailure = { throw BridgeException("unavailable", "'${row.path}' could not be opened: $it") })
        val handle = opening.handle.get()
        try {
            if (identityNow() != row.identity) moved()
            return body(opening.totalSize.get()) { offset, length ->
                client.syncService.readContentRange(handle, offset, length).fold(onSuccess = { it.getOrNull() }, onFailure = { null })
            }
        } finally {
            runCatching { client.syncService.closeContentStream(handle) }
        }
    }

    /**
     * The stored thumbnail of the shared file [fileId] for a [maxEdge]-pixel request, its classes read from a fresh
     * listing of its folder: Explorer's thumbnail handler has only the placeholder's identity (PL4). Null for none.
     */
    suspend fun thumbnailListed(realmId: String, fileId: String, parentFileId: String, maxEdge: Int): ByteArray? {
        val listed = client.fileService.defaultFileSystem.listSharedFolder(realmId, parentFileId).fold(
            onSuccess = { list -> list.toList().mapNotNull(SharedFileRow::of).firstOrNull { it.fileId == fileId } },
            onFailure = { throw BridgeException("unavailable", "shared file '$fileId' could not be listed: $it") },
        ) ?: throw BridgeException("not_found", "shared file '$fileId' is gone")
        val row = LinuxDriveMount.Row(
            "/$fileId", false, 0, 0, "", "", null,
            SharedSource(realmId, fileId, parentFileId, root = false, thumbnails = listed.thumbnails),
        )
        return thumbnail(row, maxEdge)
    }

    override suspend fun thumbnail(row: LinuxDriveMount.Row, maxEdge: Int): ByteArray? {
        val source = row.shared!!
        val wanted = sharedThumbnailClass(maxEdge, source.thumbnails) ?: return null
        return client.fileService.defaultFileSystem.readSharedThumbnail(source.realmId, source.fileId, wanted).fold(
            onSuccess = { (it as? TByteArray)?.get() },
            // An error, never "none": the system caches "none" until the content version moves.
            onFailure = { throw BridgeException("unavailable", "thumbnail '$wanted' of '${row.path}': $it") },
        )
    }
}
