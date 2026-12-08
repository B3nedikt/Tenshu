package app.tenshu.control.bridge

import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.file.shared.SharedFileRow
import org.tenshu.core.file.system.listPlacements
import org.tenshu.core.file.system.listSharedFolder
import org.tenshu.core.fold
import org.tenshu.file.client.fileService
import org.tenshu.identity.SharedRealmMembership
import org.tenshu.identity.client.identityService
import org.tenshu.identity.getSharedRealmMemberships
import org.tenshu.sync.client.syncService
import org.tenshu.sync.getEndedSharedRealms
import app.tenshu.control.bridge.MemberPlacements.Placement

/**
 * Where a row of the mount comes from when it is not the personal realm's: a file or folder of a shared realm, under
 * a member's placement (`drive-shared-placements.md` §4.1, §5, PL2).
 */
internal data class SharedSource(
    val realmId: String,
    /** The `SharedFile`'s id; empty for a placement whose wrapper root has not synced in yet (drawn empty, §4.6). */
    val fileId: String,
    /** Its parent's id: what a fresh read of the row lists, to check its content has not moved on. */
    val parentFileId: String,
    /** The placement's own folder: renamed, moved and removed as the placement (P-D5); everything under it is read-only. */
    val root: Boolean,
    /** The thumbnail classes the realm holds for it, smallest first (PL1c). */
    val thumbnails: List<String> = emptyList(),
)

/**
 * A member's placements as the file managers draw them (`drive-shared-placements.md` PL2 for the Linux mount, PL3 for
 * Finder): which are shown, where, and the rows of each realm's tree under it. Pure apart from [read], so it is tested
 * off Linux and off macOS.
 */
internal object LinuxDrivePlacements {

    /**
     * One read of the member's placements: each drawn realm's rows (placement first), and the owner's shared folders.
     * [unread]: realms drawn whose tree could not be read, with no earlier read to keep: not in [byRealm] at all.
     */
    class Snapshot(
        val byRealm: Map<String, List<LinuxDriveMount.Row>>,
        val ownerShared: Set<String>,
        val unread: Set<String> = emptySet(),
    ) {
        val rows: List<LinuxDriveMount.Row> get() = byRealm.values.flatten()

        companion object {
            val EMPTY = Snapshot(emptyMap(), emptySet())
        }
    }

    /**
     * The placements, memberships, ended shares and each drawn realm's tree, read through [client], against the
     * [personal] listing (path to is-folder). ⚠⚠ Throws when memberships, ended shares or placements cannot be read:
     * guessing "not a member" or "not ended" from an error would hide a share or show one whose access is gone, so
     * the caller keeps what it drew. A realm whose tree cannot be read keeps its rows from [previous], moved to where
     * its placement is now.
     */
    suspend fun read(
        client: TenshuClient,
        personal: Map<String, Boolean>,
        previous: Snapshot,
        drawnAtMillis: Long,
        log: (String) -> Unit,
        clash: (Placement, String) -> Unit = { _, _ -> },
    ): Snapshot {
        val memberships = client.identityService.getSharedRealmMemberships().fold(
            onSuccess = { it?.toList().orEmpty() },
            onFailure = { throw IllegalStateException("memberships: $it") },
        )
        val ended = client.syncService.getEndedSharedRealms().fold(
            onSuccess = { list -> list?.toList()?.map { it.get() }?.toSet().orEmpty() },
            onFailure = { throw IllegalStateException("ended shares: $it") },
        )
        val fs = client.fileService.defaultFileSystem
        val placements = fs.listPlacements().fold(
            onSuccess = { list -> list.toList().map { Placement(it.sharedRealmId.get(), it.parentPath.get(), it.name.get()) } },
            onFailure = { throw IllegalStateException("placements: $it") },
        )
        val roles = memberships.groupBy({ it.sharedRealmId.get() }, { it.role.get() })
        val shown = MemberPlacements.shown(
            placements,
            memberRealms = roles.filterValues { SharedRealmMembership.Role.MEMBER in it }.keys,
            ownerRealms = roles.filterValues { SharedRealmMembership.Role.OWNER in it }.keys,
            ended = ended,
            personalPaths = personal,
            clash = clash,
        )
        val next = LinkedHashMap<String, List<LinuxDriveMount.Row>>()
        val unread = HashSet<String>()
        for ((at, p) in shown.member) {
            val read = rows(p.realmId, at, drawnAtMillis) { parent ->
                fs.listSharedFolder(p.realmId, parent).fold(
                    onSuccess = { list -> list.toList().mapNotNull(SharedFileRow::of) },
                    onFailure = { log("the shared folder at '$at' could not be listed: $it"); null },
                )
            }
            if (read != null && read.size >= ROW_LIMIT) log("the shared folder at '$at' is cut at ${read.size} entries")
            next[p.realmId] = read ?: previous.byRealm[p.realmId]?.let { old ->
                val oldRoot = old.first().path
                old.map { r -> r.copy(path = LinuxDriveWrites.moved(r.path, oldRoot, at) ?: r.path) }
            } ?: run {
                unread += p.realmId
                continue
            }
        }
        return Snapshot(next, shown.ownerShared, unread)
    }

    /**
     * The rows of the realm [realmId] under the placement at [at]: the placement itself, then the wrapper root's tree,
     * parents first. [list] answers a folder's children, or null when they cannot be read: then the whole answer is
     * null, and the caller keeps what it drew before rather than drawing a share with files missing.
     *
     * No wrapper root yet (the realm's rows have not synced in, §4.6): the placement alone, empty.
     */
    suspend fun rows(
        realmId: String,
        at: String,
        drawnAtMillis: Long,
        limit: Int = ROW_LIMIT,
        list: suspend (parentFileId: String) -> List<SharedFileRow>?,
    ): List<LinuxDriveMount.Row>? {
        val top = list(SharedFile.ROOT_PARENT) ?: return null
        val wrapper = top.firstOrNull { it.isFolder && it.parentFileId == SharedFile.ROOT_PARENT }
        val out = ArrayList<LinuxDriveMount.Row>()
        out += folderRow(at, drawnAtMillis, SharedSource(realmId, wrapper?.fileId.orEmpty(), SharedFile.ROOT_PARENT, root = true))
        if (wrapper == null) return out
        val seen = hashSetOf(wrapper.fileId)
        var level = listOf(wrapper.fileId to at)
        while (level.isNotEmpty()) {
            val next = ArrayList<Pair<String, String>>()
            for ((folderId, folderPath) in level) {
                val children = list(folderId) ?: return null
                val names = HashSet<String>()
                for (child in children.sortedBy { it.fileId }) {
                    if (child.parentFileId != folderId || !seen.add(child.fileId)) continue
                    // A name a file system cannot hold, or one taken by a sibling: not drawn.
                    if (child.name.isEmpty() || '/' in child.name || child.name == "." || child.name == "..") continue
                    if (!names.add(child.name)) continue
                    val path = "$folderPath/${child.name}"
                    val source = SharedSource(realmId, child.fileId, folderId, root = false, thumbnails = child.thumbnails)
                    if (child.isFolder) {
                        out += folderRow(path, child.metadata.modifiedAt ?: drawnAtMillis, source)
                        next += child.fileId to path
                    } else {
                        out += LinuxDriveMount.Row(
                            path = path,
                            isFolder = false,
                            // ⚠ A row written before PL1b has no size until the owner's reconciler backfills it; until
                            // then it lists as empty, and a read of it fails the stream's size check (EIO).
                            size = child.metadata.size ?: 0L,
                            modifiedAtMillis = child.metadata.modifiedAt ?: drawnAtMillis,
                            identity = identityOf(realmId, child),
                            version = "",
                            contentId = child.contentId.ifBlank { null },
                            shared = source,
                        )
                    }
                    if (out.size >= limit) return out
                }
            }
            level = next
        }
        return out
    }

    /**
     * The cache's key for a shared file's bytes: its content id, which moves on every overwrite, within its realm.
     * ⚠ Never the personal `id:` key, even for the same content id: a personal row going away drops its key from the
     * cache, and must not take a shared file's bytes with it.
     */
    fun identityOf(realmId: String, row: SharedFileRow): String =
        if (row.contentId.isNotBlank()) "shared:$realmId:${row.contentId}"
        else "shared:$realmId:${row.fileId}\n${row.metadata.size}\n${row.metadata.modifiedAt}"

    /**
     * The [shared] rows (each realm's placement and its tree, as [rows] drew them) as they stand beside the [personal]
     * listing **now**. The placements are read every 30 s; the personal listing changes in between:
     * - a placement whose parent folder has gone (renamed, deleted) is drawn at the top level, as [shown] would, rather
     *   than dropped by the tree for want of a parent: ⚠ a share must not vanish until a later read succeeds;
     * - a placement whose path a personal entry now holds is not drawn, as in [shown]: ⚠ else both map to one inode
     *   and the personal files appear inside the read-only folder, where `rm -r` would treat them as shared.
     */
    fun beside(personal: List<LinuxDriveMount.Row>, shared: List<LinuxDriveMount.Row>): List<LinuxDriveMount.Row> =
        beside(personal.associate { it.path to it.isFolder }, shared)

    /** [beside], against the personal listing as path to is-folder. */
    fun beside(personalPaths: Map<String, Boolean>, shared: List<LinuxDriveMount.Row>): List<LinuxDriveMount.Row> {
        val taken = HashSet<String>()
        val out = ArrayList<LinuxDriveMount.Row>(shared.size)
        for ((_, realmRows) in shared.groupBy { it.shared!!.realmId }) {
            val root = realmRows.firstOrNull { it.shared!!.root } ?: continue
            val parent = root.path.substringBeforeLast('/').ifEmpty { "/" }
            val at = if (parent == "/" || personalPaths[parent] == true) root.path else "/" + root.path.substringAfterLast('/')
            if (at in personalPaths || !taken.add(at)) continue
            if (at == root.path) out += realmRows
            else realmRows.mapTo(out) { r -> r.copy(path = LinuxDriveWrites.moved(r.path, root.path, at) ?: r.path) }
        }
        return out
    }

    /** The placement root [path] is at or under, among [roots] (placement paths); null for a personal path. */
    fun rootOf(path: String, roots: Collection<String>): String? =
        roots.firstOrNull { path == it || path.startsWith("$it/") }

    private fun folderRow(path: String, modifiedAtMillis: Long, source: SharedSource) =
        LinuxDriveMount.Row(path, true, 0, modifiedAtMillis, "", "", null, source)

    /** Rows drawn per realm at most: a share past this is cut, and the cut logged. */
    const val ROW_LIMIT = 200_000
}
