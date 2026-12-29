package org.tenshu.sync.proxy

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock as locked
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.common.proxy.DataObserver
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.ObserverPhase
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.util.HlcStamp
import org.tenshu.core.common.util.sha256
import org.tenshu.core.common.util.toHexLower
import org.tenshu.core.common.util.toStamp
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.entity.optionalFieldValue
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.CreatedAt
import org.tenshu.core.time.UnixInstant
import org.tenshu.core.file.File
import org.tenshu.core.file.Folder
import org.tenshu.core.file.TRASH_ROOT
import org.tenshu.core.file.placement.Placement
import org.tenshu.core.common.content.contentSegmentBytes
import org.tenshu.core.common.content.contentSegmentCount
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.file.shared.SharedFileMetadata
import org.tenshu.core.file.shared.SharedFileThumbnails
import org.tenshu.core.file.system.isDotSegment
import org.tenshu.core.schema.isSubtypeOf
import org.tenshu.core.schema.propertyRef
import org.tenshu.identity.OwnedRealmMaster
import org.tenshu.identity.RealmReclaim
import org.tenshu.identity.RetainedRealmKey
import org.tenshu.identity.SharePublication
import org.tenshu.identity.SharedRealmMembership
import org.tenshu.sync.common.SHARED_FILE_ID_DOMAIN
import org.tenshu.sync.common.derivedSharedFileId

/**
 * ⭐ The live folder (`shared-realm-lifecycle.md` §3, phase SL-5): on an owner device, makes each shared realm this
 * account owns follow the personal folder its `Placement` names. New, edited, renamed, moved and deleted files at any
 * depth reach members, because the reconciler compares the two trees and writes the difference as ordinary rows.
 *
 * ## ⚠⚠ The guards (§3.3, §10.2's SL-5 entry preconditions)
 *
 * 1. **Absence is not a delete.** A realm row is soft-deleted only when its [SharePublication] names a personal path
 *    whose deletion point is newer than the version that was published. A device still catching up holds no such
 *    point; a path deleted long ago and since re-created holds one older than the re-creation. A row with no
 *    publication is never deleted (a share created before SL-5 is adopted on its first pass instead).
 * 2. **Never over a newer write it has not explained** ([SharePublications.explains]). A row is changed only while no
 *    write newer than the one its publication describes has reached this device, so a lagging device that has
 *    another owner device's restore or delete but not yet its personal cause leaves the row alone. Each write then
 *    re-checks the row's version right before it saves, so an ingest landing mid-pass is never overwritten either.
 * 3. **Only after complete pulls.** A pass runs only once a complete pull of the realm *and* of the personal realm
 *    started after the previous pass, so a move that arrives as a create and a tombstone in two pages is one change.
 * 4. **Only on the realm's current key.** A device behind a rotation publishes nothing.
 * 5. **Content first** (R3): a row names content only once it is in the realm, and described where rows push edges.
 *    A copy that fails holds its row for the next pass; nothing is dropped.
 * 6. **The shared folder itself gone pauses the share** (§3.5, decision 2): a move and a delete look alike at the root,
 *    and guessing wrong costs every member's copy. Nothing is written.
 *
 * ⚠ Owner devices only (they hold [OwnedRealmMaster]); the relay refuses a member's writes anyway (§4.4).
 */
class ShareReconciler internal constructor(
    /**
     * What the passes read and write through: the proxy caller in production (SC-Q1). ⚠ Its writes
     * must reach the engine's `SyncObserver`, which is on this context's proxy registry, the one this
     * observer registers itself on.
     */
    internal val sessionContext: SessionContext,
    private val realmRegistry: RealmRegistry,
    private val files: SharedRealmFiles,
    private val publications: SharePublications,
    /**
     * Puts a content into the realm under `propertyId` and names every blob of it, describing nothing
     * ([SyncObserver.reconcileRealmContent], which waits while the relay refuses the realm).
     */
    private val placer: suspend (contentId: String, realmId: String, propertyId: String) -> RealmContentDescribe,
    /**
     * [placer] for a thumbnail class, which must put its chunks back even where the realm's manifest names them
     * (`drive-shared-placements.md` §11.7). ⚠⚠ A thumbnail has no revive: its edge is regenerable, so the relay un-frees
     * a freed one on the row's push and **leaves its refs in the deletion queue**. Only a PUT takes a ref out of it, and
     * a placement that found the manifest and wrote nothing would list a class the sweep then deletes (a restore).
     */
    private val thumbnailPlacer: suspend (contentId: String, realmId: String, propertyId: String) -> RealmContentDescribe = placer,
    private val describeAll: suspend (realmId: String, contents: Map<String, List<String>>) -> Boolean,
    /** Whether a member on the realm's current key can open a content's manifest (SL-3's re-seal rule). */
    private val readable: suspend (contentId: String, realmId: String) -> Boolean,
    private val personalVersion: (DataId) -> org.tenshu.core.time.HybridLogicalClock?,
    private val personalDeletionPoint: (DataId) -> org.tenshu.core.time.HybridLogicalClock?,
    /** Waits for this pass's writes to be sealed, and says whether the emit consumer was there to seal them. */
    private val awaitEmitIdle: suspend () -> org.tenshu.sync.common.EmitWaitResult,
    /**
     * Whether this device's runtime for the realm seals under the realm's current key and opens every retired key it
     * holds: the gate SL-3's re-seal pass uses ([SyncObserver.sealsUnderCurrentKey]).
     */
    private val sealsUnderCurrentKey: (realmId: String) -> Boolean,
    private val scope: CoroutineScope,
    private val maxWritesPerPass: Int = MAX_WRITES_PER_PASS,
    /** The clock [thumbnailTries]' back-off reads. */
    private val nowMs: () -> Long,
) : DataObserver {

    private val reclaims = RealmReclaims(sessionContext)
    private val passLock = Mutex()
    private val stateLock = reentrantLock()
    private var running: Job? = null

    /**
     * Per realm: the pull counts the next pass must see a complete pull after (guard 3), and the runtime the realm count
     * was read from. ⚠⚠ A runtime's [RealmRuntime.pulls] starts again at 0 when the realm re-registers (a re-admission, a
     * rotation, an undo's restore), so a count kept from the old runtime would hold every pass back until the new one had
     * pulled as many times again: minutes to an hour on an idle device, and only a restart cleared it (SL-8's D9 and D12).
     */
    private class Mark(val runtime: RealmRuntime, val realmPulls: Long, val personalPulls: Long)

    private val marks = mutableMapOf<String, Mark>()

    /** Realms with a change since their last finished pass. Every realm starts dirty, so each runs once per process. */
    private val clean = mutableSetOf<String>()

    /** Personal root path per realm, from the last pass: a personal change under it dirties that realm alone. */
    private val roots = mutableMapOf<String, String>()

    /** `realm/fileId` → the version of an unpublished row that differed from this device's tree when a pass first saw it. */
    private val awaitingAdoption = mutableMapOf<String, HlcStamp?>()

    /** Realms whose last pass found the shared folder gone (§3.5). In memory: the next pass looks again. */
    private val paused = mutableSetOf<String>()

    /** When a thumbnail class the owner did not hold may be asked for again, and the wait after that. */
    private class ThumbnailTry(val nextAtMs: Long, val waitMs: Long)

    /**
     * `realm/fileId/contentId/class` → the back-off of a thumbnail class this device could not place
     * (`drive-shared-placements.md` §11.1). In memory, like [awaitingAdoption]: a restart asks once more. The content id
     * is in the key, so a new version of the file starts again with no wait.
     */
    private val thumbnailTries = mutableMapOf<String, ThumbnailTry>()

    /** How many realm passes ran to the end in this process: lets a test tell "ran and wrote nothing" from "never ran". */
    @kotlin.concurrent.Volatile
    var passesRun: Int = 0
        private set

    /** Test seam: called as the pass reads the shared folder's `Placement` and walks each personal path. */
    internal var onSourceRead: ((path: String) -> Unit)? = null

    /** Test seam: called right before each row write, so a test can land an ingest between a plan and its write. */
    var beforeWrite: ((realmId: String, fileId: String) -> Unit)? = null

    init {
        // ⚠⚠ Store-wide, on the proxy's registry: it skips a realm it believes unchanged, and only a
        // save or delete it observes says otherwise. Seeing one session, it never learned that the
        // owner changed a shared folder from an app, and the members waited for an ingest or a
        // restart. On the proxy every save reaches it, for as long as the engine's [scope] runs.
        // Sync core: after relation maintenance, before feature policy.
        sessionContext.proxy.addStoreWideObserver(this, ObserverPhase.SYNC_CORE, scope)
    }

    /** Whether the last pass over [realmId] found its shared folder gone, and so wrote nothing (§3.5). */
    fun isPaused(realmId: String): Boolean = stateLock.locked { realmId in paused }

    /** From the sync cycle; never blocks it. */
    fun onSyncCycle() {
        if (running?.isActive == true) return
        running = scope.launch {
            try {
                passAll()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                println("ShareReconciler -> pass failed (the next cycle retries): ${e.message}")
            }
        }
    }

    /** One pass over every owned realm. Internal so a test can run it to completion. */
    internal suspend fun passAll() = passLock.withLock {
        for (runtime in realmRegistry.sharedRuntimesWithRelay()) {
            val realmId = runtime.context.ownerId
            if (!owns(realmId)) {
                forgetThumbnailTries(realmId)
                continue
            }
            if (!pulledSinceLastPass(realmId)) continue
            // ⚠ A thumbnail class whose back-off ran out makes the realm dirty again: nothing else would, since the owner's
            // backfill can make it without the file changing (`drive-shared-placements.md` §11.1).
            if (thumbnailRetryDue(realmId)) stateLock.locked { clean -= realmId }
            if (stateLock.locked { realmId in clean }) continue
            stateLock.locked { clean += realmId }
            var finished = false
            try {
                finished = pass(realmId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // One realm's failure is not the others': it stays dirty (below) and the next cycle tries it again.
                println("ShareReconciler -> $realmId: pass failed (the next cycle retries): ${e.message}")
            } finally {
                rearm(realmId)
                passesRun++
                if (!finished) stateLock.locked { clean -= realmId }
            }
        }
    }

    private fun forgetThumbnailTries(realmId: String) = stateLock.locked {
        thumbnailTries.keys.removeAll { it.startsWith("$realmId/") }
    }

    private fun thumbnailRetryDue(realmId: String): Boolean {
        val now = nowMs()
        return stateLock.locked { thumbnailTries.any { (key, next) -> key.startsWith("$realmId/") && now >= next.nextAtMs } }
    }

    // ---- DataObserver: what dirties a realm ----------------------------------------------------------------------

    override fun onDataSaved(data: Data, origin: WriteOrigin) {
        val dataId = sessionContext.getDataId(data) ?: return
        dirty(dataId)
    }

    override fun onDataDeleted(dataId: DataId, origin: WriteOrigin) = dirty(dataId)

    private fun dirty(dataId: DataId) {
        when (dataId.type.get()) {
            File.ID -> {
                val path = (dataId as? DataId.StringDataId)?.keyValue?.get() ?: return
                // ⚠ Only the realms whose folder holds the path: a photo backed up elsewhere walks no share. A shared folder
                // that moves rewrites its `Placement`, which dirties every realm below.
                val hit = stateLock.locked { roots.filterValues { path == it || path.startsWith("$it/") }.keys }
                if (hit.isNotEmpty()) stateLock.locked { clean -= hit }
            }
            SharedFile.ID, SharePublication.ID, Placement.ID, RealmReclaim.ID, RetainedRealmKey.ID,
            SharedRealmMembership.ID -> stateLock.locked { clean.clear() }
        }
    }

    // ---- the gates -----------------------------------------------------------------------------------------------

    /** Guard 3. The first look at a realm only takes the marks. */
    private fun pulledSinceLastPass(realmId: String): Boolean {
        val runtime = realmRegistry.runtimeFor(realmId) ?: return false
        val mark = marks[realmId]?.takeIf { it.runtime === runtime } ?: run {
            // The first look, or a runtime registered since the mark: its count means nothing here. Take it now.
            rearm(realmId)
            return false
        }
        return runtime.pulls.completeSince(mark.realmPulls) && realmRegistry.personalPulls.completeSince(mark.personalPulls)
    }

    private fun rearm(realmId: String) {
        val runtime = realmRegistry.runtimeFor(realmId) ?: return
        marks[realmId] = Mark(runtime, runtime.pulls.observe(), realmRegistry.personalPulls.observe())
    }

    /** Guard 4: this device's current key of [realmId] has already been retired by a rotation it is behind. */
    private fun behindRotation(realmId: String): Boolean = runCatching {
        val membership = sessionContext.database.getData(
            DataId.StringDataId.create(sessionContext.context, SharedRealmMembership.ID, realmId),
        ) as? SharedRealmMembership ?: return true
        val keyId = sha256(membership.wrappedMasterKey.get()).toHexLower()
        sessionContext.database.getData(
            DataId.StringDataId.create(
                sessionContext.context, RetainedRealmKey.ID, RetainedRealmKey.compositeKey(realmId, keyId),
            ),
        ) != null
    }.getOrDefault(true)

    // ---- one pass ------------------------------------------------------------------------------------------------

    /** A personal row under the shared folder. */
    private class PNode(
        val path: String,
        val name: String,
        val isFolder: Boolean,
        val contentId: String,
        val version: HlcStamp?,
        /** A folder's `CreatedAt`, which a move keeps and a new folder at the same path does not share: its identity. */
        val createdAt: Long? = null,
        /** A leaf's size and date, which its row carries (`drive-shared-placements.md` §4.3). [SharedFileMetadata.NONE] on a folder. */
        val metadata: SharedFileMetadata = SharedFileMetadata.NONE,
        val children: MutableList<PNode> = mutableListOf(),
    )

    /** A realm row as this device holds it. */
    /**
     * The size and date [node]'s row carries. ⚠⚠ A size over the cut says "segmented" and names the segments the row
     * keeps alive (`file-large-file-segments.md` §11.10), so only the copy that read the index may set one: here the
     * row's own size stays while it names the same content, and a personal size over the cut is never taken.
     */
    private fun rowMetadata(node: PNode, before: RRow?): SharedFileMetadata {
        val cut = sessionContext.context.contentSegmentBytes()
        fun over(size: Long?) = size != null && contentSegmentCount(size, cut) > 0
        val kept = before?.takeIf { it.contentId == node.contentId }?.metadata?.size
        return if (over(kept) || over(node.metadata.size)) node.metadata.copy(size = kept) else node.metadata
    }

    /**
     * [rowMetadata] for content this pass just placed: [segmentedSize] is its index's size, the one size a row naming
     * segmented content may carry, and content placed as one object never carries a size over the cut.
     */
    private fun placedMetadata(node: PNode, segmentedSize: Long?): SharedFileMetadata {
        val personal = node.metadata.size
        return when {
            segmentedSize != null -> node.metadata.copy(size = segmentedSize)
            personal != null && contentSegmentCount(personal, sessionContext.context.contentSegmentBytes()) > 0 -> node.metadata.copy(size = null)
            else -> node.metadata
        }
    }

    private class RRow(
        val fileId: String,
        val parent: String,
        val name: String,
        val isFolder: Boolean,
        val contentId: String,
        val metadata: SharedFileMetadata,
        /** The thumbnail classes the row lists (`drive-shared-placements.md` §11.3). */
        val thumbnails: Set<String>,
    )

    /** A row this pass wrote, and what its publication must say once the write's version is known. */
    private class Written(val fileId: String, val sourcePath: String, val sourceVersion: HlcStamp?, val edged: Boolean)

    /**
     * Reconciles [realmId] once. Returns `false` when the pass must run again even with nothing new arriving: a copy
     * or describe that failed, an ingest that landed mid-pass, the write budget spent. Everything else it leaves alone
     * (a row it cannot explain yet, a file still uploading) waits for the change that settles it, which dirties the
     * realm again.
     */
    internal suspend fun pass(realmId: String): Boolean {
        // ⚠⚠ Guard 4. Behind a rotation, or a runtime not yet on the current key (just after this device finished an
        // abandoned rotation; on iOS route 1 before another app's rotation reached this process): a row written now
        // would be sealed under a key peers refuse after its cutoff, with its publication saved anyway.
        if (behindRotation(realmId) || !sealsUnderCurrentKey(realmId)) return false
        // ⚠ Watched before it is walked: a share paused because its folder is gone must wake when the folder comes back,
        // and only a change under a watched path dirties a realm.
        placementPath(realmId)?.let { path -> stateLock.locked { roots[realmId] = path } }
        val root = sourceRoot(realmId)
        // ⚠⚠ Guard 2's re-check reads against these, so they are read **before** the rows: a write landing in between then
        // reads as newer than the plan (and the row is skipped), never as the version a stale row was planned from.
        val planned = files.allRowsOf(realmId).mapNotNull { text(it, SharedFile.Field.FILE_ID) }
            .associateWith { publications.versionOf(rowId(realmId, it)) }
        val rows = files.allRowsOf(realmId).mapNotNull(::rowOf).associateBy { it.fileId }
        val wrapper = root?.let { wrapperOf(realmId, it, rows) }
        // ⚠⚠ A different folder now at the shared folder's path (it was renamed or trashed, and another one made in its
        // place) is not the share: publishing it would delete every member's copy and send them a folder nobody shared.
        val rootPublication = wrapper?.let { publications.of(realmId, it) }
        val bound = rootPublication?.sourceIdentity?.takeIf { it.isNotEmpty() }
        val identity = root?.createdAt?.toString().orEmpty()
        // ⚠⚠ With no identity on both sides (a folder from before `CreatedAt`), the path itself must not have been deleted
        // since the share was published from it: a folder made there afterwards is a different one.
        val pathRecreated = root != null && rootPublication != null &&
            personalDeletionPoint(personalId(root.path))?.toStamp()?.let { point ->
                rootPublication.sourceVersion.let { it == null || point > it }
            } == true
        val sameFolder = if (bound != null && identity.isNotEmpty()) bound == identity else !pathRecreated
        if (root == null || wrapper == null || !sameFolder) {
            if (stateLock.locked { paused.add(realmId) }) {
                println("ShareReconciler -> $realmId is paused: its shared folder is gone, so nothing is published or removed")
            }
            // ⚠ A paused pass asks for nothing, so a due try would dirty the realm and run a full pass every cycle.
            forgetThumbnailTries(realmId)
            return true
        }
        stateLock.locked { paused -= realmId }

        val state = reclaims.stateOf(realmId)
        val edges = RealmReclaim.State.emitsEdges(state)
        val rotated = realmRegistry.runtimeFor(realmId)?.context?.historicalDerivedKeys?.isNotEmpty() == true
        val pubs = rows.keys.associateWith { id ->
            publications.of(realmId, id)?.let { publications.settleReSend(it, rowId(realmId, id)) }
        }
        val byPath = pubs.values.filterNotNull().groupBy { it.sourcePath }
        val personal = mutableMapOf<String, PNode>()
        fun index(node: PNode) {
            personal[node.path] = node
            node.children.forEach(::index)
        }
        index(root)

        // -- matching: personal path → realm fileId --------------------------------------------------------------
        val matched = mutableMapOf(root.path to wrapper)
        val claimed = mutableSetOf(wrapper)
        fun kindOf(id: String, node: PNode) = rows[id]?.isFolder == node.isFolder
        fun liveChildren(parent: String) = rows.values.filter { it.parent == parent }.sortedBy { it.fileId }

        fun byPublication(node: PNode): String? = byPath[node.path].orEmpty()
            .map { it.fileId }
            .filter { it !in claimed && it in rows && kindOf(it, node) }
            .sortedWith(compareBy({ rows.getValue(it).parent == SharedFile.REMOVED_PARENT }, { it }))
            .firstOrNull()

        fun byName(node: PNode, parentId: String): String? = liveChildren(parentId).firstOrNull { row ->
            row.fileId !in claimed && row.name == node.name && row.isFolder == node.isFolder &&
                pubs[row.fileId]?.sourcePath.let { it == null || it == node.path || it !in personal }
        }?.fileId

        fun matchTree(node: PNode) {
            val parentId = matched[node.path]
            for (child in node.children.sortedBy { it.name }) {
                val id = byPublication(child) ?: parentId?.let { byName(child, it) }
                if (id != null) {
                    matched[child.path] = id
                    claimed += id
                }
                matchTree(child)
            }
        }
        matchTree(root)

        // A move: the personal source of an unclaimed row is gone, and the same file (by content) or a folder of the same
        // name is new elsewhere in the tree. ⚠ Best effort (§3.2): a miss shows members a removal and an addition.
        fun sourceGone(id: String) = pubs[id]?.sourcePath.let { it == null || it !in personal }
        fun moveMatch(node: PNode) {
            for (child in node.children.sortedBy { it.name }) {
                if (child.path !in matched) {
                    val id = rows.values
                        .filter { it.fileId !in claimed && it.isFolder == child.isFolder && sourceGone(it.fileId) }
                        // ⚠ A deleted row comes back only through its own publication, and only for personal news since
                        // its delete (the restore rule below); matched without it, the file would never be published.
                        .filter { row ->
                            row.parent != SharedFile.REMOVED_PARENT || pubs[row.fileId]?.sourceVersion.let { recorded ->
                                pubs[row.fileId] != null && child.version != null && (recorded == null || child.version > recorded)
                            }
                        }
                        // ⚠ A folder follows only a proven move: its old path is deleted since it was published. A folder of
                        // the same name elsewhere is otherwise a different folder, and would bring the old one's files along.
                        .filter { row ->
                            !child.isFolder || pubs[row.fileId]?.let { pub ->
                                deletionPointOf(pub.sourcePath)?.let { point -> pub.sourceVersion == null || point > pub.sourceVersion } == true
                            } == true
                        }
                        .filter { if (child.isFolder) it.name == child.name else it.contentId.isNotEmpty() && it.contentId == child.contentId }
                        .sortedWith(compareBy({ it.parent == SharedFile.REMOVED_PARENT }, { it.fileId }))
                        .firstOrNull()?.fileId
                    if (id != null) {
                        matched[child.path] = id
                        claimed += id
                        // Its children follow by name, under the row they already sit in.
                        matchTree(child)
                    }
                }
                moveMatch(child)
            }
        }
        moveMatch(root)

        // -- writes, parents before children ---------------------------------------------------------------------
        var complete = true
        var budget = maxWritesPerPass
        // Whether the write walk stopped at its budget, so rows past that point were never looked at.
        var walkCut = false
        val written = mutableListOf<Written>()

        fun tryKey(fileId: String, contentId: String, thumbnailClass: String) = "$realmId/$fileId/$contentId/$thumbnailClass"
        val consideredTries = mutableSetOf<String>()

        /** The classes [node]'s row should ask the owner's store for now: carried by its kind, not listed, not waiting. */
        fun thumbnailsDue(node: PNode, fileId: String, listed: Set<String>): List<String> {
            if (node.isFolder || node.contentId.isEmpty() || !SharedFileThumbnails.carriedBy(node.name)) return emptyList()
            SharedFileThumbnails.CLASSES.mapTo(consideredTries) { tryKey(fileId, node.contentId, it) }
            val now = nowMs()
            return SharedFileThumbnails.CLASSES.filter { thumbnailClass ->
                thumbnailClass !in listed && stateLock.locked {
                    thumbnailTries[tryKey(fileId, node.contentId, thumbnailClass)]
                }.let { it == null || now >= it.nextAtMs }
            }
        }

        /**
         * ⭐ Places each of [classes] for [node], under its own property (`drive-shared-placements.md` §11.2), answering
         * `thumbnail content id → refs` for those that landed. ⚠ Best effort: a class the owner does not hold (not made
         * yet, or nothing renders the file) waits out a back-off and is asked again, since the backfill may make it later
         * without the file changing (§11.1). It never holds the row back.
         */
        suspend fun placeThumbnails(node: PNode, fileId: String, classes: List<String>): Map<String, Pair<String, List<String>>> {
            val placed = mutableMapOf<String, Pair<String, List<String>>>()
            for (thumbnailClass in classes) {
                val thumbnailId = sharedThumbnailContentId(node.contentId, thumbnailClass)
                val key = tryKey(fileId, node.contentId, thumbnailClass)
                val refs = when (val result = thumbnailPlacer(thumbnailId, realmId, SharedFileThumbnails.propertyId(thumbnailClass))) {
                    is RealmContentDescribe.Described -> result.refs
                    is RealmContentDescribe.Freed -> result.refs
                    RealmContentDescribe.Unsourced, RealmContentDescribe.Failed -> null
                }
                stateLock.locked {
                    if (refs != null) {
                        thumbnailTries.remove(key)
                    } else {
                        val wait = thumbnailTries[key]?.let { minOf(it.waitMs * 2, THUMBNAIL_RETRY_MAX_MS) } ?: THUMBNAIL_RETRY_MIN_MS
                        thumbnailTries[key] = ThumbnailTry(nowMs() + wait, wait)
                    }
                }
                if (refs != null) placed[thumbnailClass] = thumbnailId to refs
            }
            return placed
        }

        suspend fun publishTarget(node: PNode, fileId: String, parentId: String, before: RRow?, onlyThumbnails: Boolean = false): Boolean {
            val contentId = if (node.isFolder) "" else node.contentId
            var thumbnails = emptySet<String>()
            // What a copy made in this call says of the content: placed at all, and its index's size when segmented.
            var placedNow = false
            var placedSize: Long? = null
            // ⚠ A personal row with no version yet (still provisional, or its stamp not yet recorded) publishes nothing:
            // no publication could say what a later delete must be newer than. Not "done" either: recording the stamp
            // dirties nothing, so the pass must run again on its own.
            if (node.version == null) return false
            if (!node.isFolder) {
                if (contentId.isEmpty()) return true // upload not finished: its contentId stamp dirties the realm (§3.5)
                val contentChanged = before == null || before.contentId != contentId ||
                    before.parent == SharedFile.REMOVED_PARENT || (edges && pubs[fileId]?.edged != true)
                if (contentChanged) {
                    // ⚠⚠ R3: in the realm (and described where rows push edges) before the row names it. A failure holds
                    // the row for the next pass, never drops it.
                    val placed = placer(contentId, realmId, SharedFile.DATA_PROPERTY_ID)
                    val placedContents = when (placed) {
                        is RealmContentDescribe.Described, is RealmContentDescribe.Freed -> placed.contentsOf(contentId)
                        RealmContentDescribe.Unsourced, RealmContentDescribe.Failed -> return false
                    }
                    placedNow = true
                    placedSize = placed.segmentedSize
                    // ⚠⚠ The same rule for its thumbnails (§11.3): a class is listed only once it is in the realm and
                    // described with the file, since the row then pushes an edge naming it. Every class is placed again:
                    // a new version's thumbnails are new content, and a restored row's may have been freed.
                    val placedThumbnails = placeThumbnails(node, fileId, thumbnailsDue(node, fileId, emptySet()))
                    val contents = placedContents + placedThumbnails.values.associate { it }
                    if (edges && !describeAll(realmId, contents)) return false
                    thumbnails = placedThumbnails.keys
                } else if (rotated && !readable(contentId, realmId)) {
                    // ⚠ SL-3's rule: a rename of a leaf no member on the current key can open would send them its name.
                    return false
                } else {
                    // The same content: its thumbnails stay, and a class it still lacks is asked for (§11.1).
                    val placedThumbnails = placeThumbnails(node, fileId, thumbnailsDue(node, fileId, before!!.thumbnails))
                    if (edges && placedThumbnails.isNotEmpty() &&
                        !describeAll(realmId, placedThumbnails.values.associate { it })
                    ) {
                        return false
                    }
                    thumbnails = before.thumbnails + placedThumbnails.keys
                    // ⚠ Nothing else to write and nothing new placed: the try is spent, the row stays as it is.
                    if (onlyThumbnails && thumbnails == before.thumbnails) {
                        budget--
                        return true
                    }
                }
            }
            val id = rowId(realmId, fileId)
            beforeWrite?.invoke(realmId, fileId)
            // ⚠⚠ And the share still points at the folder this pass walked: the content copy above suspends, and the
            // shared folder may have moved or gone meanwhile, when the share must pause instead of publishing.
            if (placementPath(realmId) != root.path || !sameFolderAt(root)) return false
            // ⚠⚠ Guard 2's re-check: an ingest that landed since the plan was read is newer than what this pass decided on.
            if (before != null && publications.versionOf(id) != planned[fileId]) return false
            // ⚠⚠ And a new row's id must still be free: another owner device adding the same file writes the same derived
            // id, and its write (or a later rename of it) can land while this pass copies content. The next pass reads it.
            if (before == null && publications.versionOf(id) != null) return false
            sessionContext.saveData(
                Entity.create<SharedFile>(
                    sessionContext.context,
                    composite = SharedFile.create(
                        context = sessionContext.context,
                        realmId = realmId,
                        fileId = fileId,
                        parentFileId = parentId,
                        name = node.name,
                        isFolder = node.isFolder,
                        contentId = contentId,
                    ),
                ) {
                    (if (placedNow) placedMetadata(node, placedSize) else rowMetadata(node, before)).applyTo(this)
                    SharedFileThumbnails.applyTo(this, thumbnails)
                },
            )
            written += Written(fileId, node.path, node.version, edged = edges)
            budget--
            return true
        }

        /**
         * ⚠ Adoption: a row from a share made before SL-5, or written by another device whose publication is on its way.
         * It is matched, not duplicated, and described as it stands now. `null` while it must wait.
         *
         * ⚠⚠ Not at once when it differs from this device's tree and another device wrote it: that may be a newer write
         * whose publication and personal cause are still on their way, and adopting its version would explain it.
         * Adopted only once it stayed the same across a later complete pull, which is when a writer's publication, saved
         * right after the row, would have arrived.
         *
         * ⚠⚠ Recorded as **unedged**: whether the write that made the row pushed an edge is unknown (a share made while
         * this device still read the realm as `OFF` pushed none). A live leaf is therefore described and re-emitted with
         * its edge once the realm reclaims, which costs one block per file.
         */
        fun adopt(id: String, node: PNode, matches: Boolean): Publication? {
            // ⚠ A personal row with no version (still provisional) gives a delete nothing to be newer than: any old
            // tombstone of the path would then prove a delete.
            if (node.version == null) return null
            val version = publications.versionOf(rowId(realmId, id))
            // ⚠ A row with no version here (one written before a rotation, not yet re-sent) never settles: there is nothing
            // to compare a later look with, and a publication with no version explains nothing.
            val settled = matches || publications.ownVersionOf(rowId(realmId, id)) != null ||
                (version != null && stateLock.locked { awaitingAdoption["$realmId/$id"] } == version)
            if (!settled) {
                stateLock.locked { awaitingAdoption["$realmId/$id"] = version }
                return null
            }
            stateLock.locked { awaitingAdoption.remove("$realmId/$id") }
            return Publication(
                realmId, id, node.path, node.version, version, edged = false,
                sourceIdentity = if (id == wrapper) identity else "",
            ).also(publications::save)
        }

        suspend fun write(node: PNode, parentId: String) {
            for (child in node.children.sortedBy { it.name }) {
                if (budget <= 0) {
                    complete = false
                    walkCut = true
                    return
                }
                val id = matched[child.path]
                if (id == null) {
                    // New here: a derived id, so two owner devices adding the same file write one row (§3.4).
                    val fresh = derivedFileId(
                        realmId, parentId, child.name, if (child.isFolder) null else child.contentId,
                        taken = rows.keys + written.map { it.fileId },
                    )
                    if (!publishTarget(child, fresh, parentId, before = null)) {
                        complete = false
                        continue
                    }
                    if (written.lastOrNull()?.fileId != fresh) continue // held: nothing to name yet
                    matched[child.path] = fresh
                    claimed += fresh
                } else {
                    val row = rows.getValue(id)
                    var publication = pubs[id]
                    val matches = row.parent == parentId && row.name == child.name &&
                        (child.isFolder || row.contentId == child.contentId)
                    if (publication == null) {
                        publication = adopt(id, child, matches)
                        if (publication == null) {
                            complete = false
                            if (child.isFolder) write(child, id)
                            continue
                        }
                    }
                    // ⚠ A size or date that differs is a rewrite and nothing more: no content moves (the contentId is the
                    // same), and it is how a row written before the slots existed gets them.
                    val differsOtherwise = !matches ||
                        (!child.isFolder && edges && !publication.edged && row.contentId.isNotEmpty()) ||
                        (!child.isFolder && row.metadata != rowMetadata(child, row))
                    // ⚠ A thumbnail class the row lacks and the owner may now hold (§11.1): asked for within the budget, and
                    // the row is rewritten only if one was placed.
                    val thumbnailsOnly = !differsOtherwise && row.parent != SharedFile.REMOVED_PARENT &&
                        thumbnailsDue(child, id, row.thumbnails).isNotEmpty()
                    if (differsOtherwise || thumbnailsOnly) {
                        val newer = child.version != null && publication.sourceVersion.let { it == null || child.version > it }
                        when {
                            // ⚠⚠ Another owner device's newer write whose personal cause has not reached this one: its
                            // publication, when it comes, dirties the realm again.
                            !publications.explains(publication, rowId(realmId, id)) -> Unit
                            // ⚠ Never publish a personal version older than the one recorded (§3.3).
                            child.version == null || publication.sourceVersion?.let { child.version < it } == true -> Unit
                            // A deleted row comes back only for personal news since its delete was recorded.
                            row.parent == SharedFile.REMOVED_PARENT && !newer -> Unit
                            !publishTarget(child, id, parentId, before = row, onlyThumbnails = thumbnailsOnly) -> complete = false
                        }
                    } else {
                        // The row is right. Its publication still names an old path (moved with its folder), or is older than
                        // this device's own last write of it (a crash between the write and the publication): it says so now.
                        val own = publications.ownVersionOf(rowId(realmId, id))
                        val lost = own != null && publication.rowVersion.let { it == null || own > it }
                        if ((publication.sourcePath != child.path || lost) && publications.explains(publication, rowId(realmId, id))) {
                            publications.save(
                                publication.copy(
                                    sourcePath = child.path,
                                    sourceVersion = listOfNotNull(child.version, publication.sourceVersion).maxOrNull(),
                                    rowVersion = if (lost) own else publication.rowVersion,
                                ),
                            )
                        }
                    }
                }
                if (child.isFolder) matched[child.path]?.let { write(child, it) }
            }
        }
        if (rows.getValue(wrapper).name != root.name) {
            // The shared folder was renamed: members see the new name.
            val publication = pubs[wrapper] ?: adopt(wrapper, root, matches = false)
            when {
                publication == null -> complete = false
                // ⚠ Never publish a personal version older than the one recorded (§3.3): another owner device renamed the
                // folder, and its publication arrived before its `Placement` and personal row did.
                root.version == null || publication.sourceVersion?.let { root.version < it } == true -> Unit
                publications.explains(publication, rowId(realmId, wrapper)) ->
                    if (!publishTarget(root, wrapper, SharedFile.ROOT_PARENT, before = rows.getValue(wrapper))) complete = false
            }
        }
        // The root row's publication binds the share to this folder: its identity where it has one, and in any case the
        // version it was published from, which a later delete of the path is compared with.
        if (bound == null) {
            when {
                pubs[wrapper] != null -> if (identity.isNotEmpty()) publications.save(pubs.getValue(wrapper)!!.copy(sourceIdentity = identity))
                rows.getValue(wrapper).name == root.name -> adopt(wrapper, root, matches = true)
            }
        }
        write(root, wrapper)

        // -- deletes: only what the personal state really removed (guard 1) --------------------------------------
        val removed = mutableSetOf<String>()
        val live = mutableListOf<String>()
        fun liveUnder(parent: String) {
            for (row in liveChildren(parent)) {
                live += row.fileId
                if (row.isFolder) liveUnder(row.fileId)
            }
        }
        liveUnder(wrapper)
        fun descendants(id: String): List<String> =
            liveChildren(id).flatMap { listOf(it.fileId) + if (it.isFolder) descendants(it.fileId) else emptyList() }
        // Where each kept row ends up: its folder's row id and its name.
        val targets = matched.entries.filter { it.key != root.path }.associate { (path, fileId) ->
            fileId to ((matched[path.substringBeforeLast('/')] ?: "") to path.substringAfterLast('/'))
        }
        for (id in live) {
            if (id in claimed || id in removed) continue
            if (budget <= 0) break
            val row = rows.getValue(id)
            val publication = pubs[id]
            // ⚠⚠ A twin (§3.4): a row this pass kept ends up at this one's name in this one's folder. The **lower id wins,
            // by the rows alone**, so every device holding the same rows deletes the same one whatever its publications
            // say: a twin is deleted only when the kept row's id is lower. It still needs every guard below (its own
            // publication, explained), and where rows push edges the kept row's publication must say its edge went out,
            // or deleting the twin could drop the content's only edge.
            val twin = targets.entries.any { (other, target) ->
                other != id && other < id && target == (row.parent to row.name) && rows[other]?.isFolder == row.isFolder &&
                    (!edges || row.isFolder || publications.of(realmId, other)?.edged == true)
            }
            val point = publication?.let { deletionPointOf(it.sourcePath) }
            // Gone from the tree, or replaced there by something of the other kind (a file where a folder was).
            val replaced = publication?.let { personal[it.sourcePath] }?.let { it.isFolder != row.isFolder } ?: true
            val deleted = publication != null && replaced && point != null &&
                publication.sourceVersion.let { it == null || point > it }
            // ⚠⚠ Guard 1: not provably removed (a device that has not seen the file yet, or a row nobody published).
            if (!twin && !deleted) continue
            // ⚠⚠ Guard 2, for the row and everything a folder's delete would take with it.
            val subtree = listOf(id) + if (row.isFolder) descendants(id) else emptyList()
            // A folder still holding a row this pass moved out: its next pass reads the folder without it.
            if (subtree.any { it in claimed }) {
                complete = false
                continue
            }
            if (subtree.any { publications.versionOf(rowId(realmId, it)) != planned[it] }) {
                complete = false
                continue
            }
            if (subtree.any { pubs[it] != null && !publications.explains(pubs[it], rowId(realmId, it)) }) continue
            // ⚠⚠ A row nobody published is never deleted, twin or not.
            if (subtree.any { pubs[it] == null }) continue
            beforeWrite?.invoke(realmId, id)
            // ⚠⚠ Each row re-checked against the plan right before its own save (a folder only once all under it went).
            // A row that moved on dirties the realm itself (its ingest is a `SharedFile` save), so the next pass decides again.
            // ⚠ Within this pass's write budget: a large folder goes over several passes, deepest rows first, and the
            // folder itself last.
            // ⚠⚠ The shared folder re-checked before each delete too: the walk suspends (a manifest read per leaf in a
            // rotated realm), and if the share should pause meanwhile, nothing more is removed from members.
            val gone = files.removeRows(
                realmId, id, limit = budget,
                stillCurrent = { placementPath(realmId) == root.path && sameFolderAt(root) },
            ) { planned[it] }
            // ⚠ Part of it held back (a manifest read that failed or a leaf SL-3 holds back): try again, even with nothing
            // new arriving, or the delete waits for an unrelated change.
            if (gone.size < subtree.size) complete = false
            for (fileId in gone) {
                removed += fileId
                val sourcePath = pubs[fileId]?.sourcePath ?: publication?.sourcePath.orEmpty()
                val sourceVersion = listOfNotNull(point, pubs[fileId]?.sourceVersion).maxOrNull()
                written += Written(fileId, sourcePath, sourceVersion, edged = edges)
            }
            budget -= gone.size
        }
        if (budget <= 0) complete = false

        // ⚠ The back-off keeps only what this pass looked at: an entry for an old version or a gone file would otherwise
        // stay due and dirty the realm on every cycle. One looked at but not asked (a guard held its row) waits again.
        // ⚠⚠ Pruned only after a walk that reached every row: one cut at its budget would forget the back-off of every
        // row past the cut, so those would be asked again at the shortest wait on every pass, never backing off.
        stateLock.locked {
            val now = nowMs()
            if (!walkCut) {
                thumbnailTries.keys.filter { it.startsWith("$realmId/") && it !in consideredTries }.forEach(thumbnailTries::remove)
            }
            thumbnailTries.entries.filter { it.key in consideredTries && now >= it.value.nextAtMs }
                .forEach { it.setValue(ThumbnailTry(now + it.value.waitMs, it.value.waitMs)) }
        }

        // -- publications, once each write has its version -------------------------------------------------------
        if (written.isNotEmpty()) {
            // ⚠⚠ A wait that returned because the consumer is gone sealed nothing: no publication may say these
            // writes went out. The rows stay as written here, unpublished, and the next pass adopts and sends them.
            if (awaitEmitIdle() == org.tenshu.sync.common.EmitWaitResult.ConsumerGone) {
                println("ShareReconciler -> $realmId: the emit consumer is gone; ${written.size} write(s) are published on a later pass")
                return false
            }
            for (w in written) {
                // ⚠⚠ Only if the row's newest write is still this one: an ingest landing meanwhile stays unexplained.
                val version = publications.ownVersionOf(rowId(realmId, w.fileId)) ?: continue
                publications.save(
                    Publication(
                        realmId, w.fileId, w.sourcePath, w.sourceVersion, version, w.edged,
                        sourceIdentity = if (w.fileId == wrapper) identity else "",
                    ),
                )
            }
            println("ShareReconciler -> $realmId: wrote ${written.size} row(s)${if (complete) "" else " (more to do)"}")
        }
        return complete
    }

    /**
     * The latest deletion point of [path] or of any folder above it: a folder's delete reaps its descendants at its own
     * point, which each child already records, and an ancestor's is read too as a backstop.
     *
     * ⚠⚠ Up to the top, not up to the shared folder's **current** path: a publication names the path the file had when
     * it was published, and the shared folder may have been renamed or moved since. Anchored on the current root, a file
     * deleted around a rename of its folder would never be proven deleted, and would stay with members.
     */
    private fun deletionPointOf(path: String): HlcStamp? {
        val points = mutableListOf<HlcStamp>()
        var current = path
        while (current.isNotEmpty() && current != "/") {
            personalDeletionPoint(personalId(current))?.toStamp()?.let(points::add)
            current = current.substringBeforeLast('/')
        }
        return points.maxOrNull()
    }

    /** The personal folder [realmId]'s `Placement` names, walked; `null` when it is gone or not a folder (§3.5). */
    private fun sourceRoot(realmId: String): PNode? {
        val rootPath = placementPath(realmId) ?: return null
        // ⚠ A shared folder moved into Trash is gone to its members, but only a delete may say so: pause.
        if (rootPath == TRASH_ROOT || rootPath.startsWith("$TRASH_ROOT/")) return null
        // ⚠⚠ Only a folder: a file created where the shared folder was would read as a share emptied of everything.
        return walk(rootPath)?.takeIf { it.isFolder }
    }

    /** The personal path [realmId]'s `Placement` names, whether or not anything is there. */
    private fun placementPath(realmId: String): String? {
        // ⚠⚠ A read that fails throws: the pass fails and the realm stays dirty. Only an answered "no Placement" pauses.
        onSourceRead?.invoke(realmId)
        val placement = sessionContext.database.getData(
            DataId.StringDataId.create(sessionContext.context, Placement.ID, realmId),
        ) ?: return null
        val parentPath = text(placement, Placement.Field.PARENT_PATH) ?: return null
        val name = text(placement, Placement.Field.NAME)?.takeIf { it.isNotEmpty() } ?: return null
        return if (parentPath == "/" || parentPath.isEmpty()) "/$name" else "$parentPath/$name"
    }

    /** Whether the personal folder at [root]'s path is still a folder, and the same one (its `CreatedAt`). One read. */
    private fun sameFolderAt(root: PNode): Boolean {
        val entity = sessionContext.database.getData(personalId(root.path), asEntity = true) as? Entity<*> ?: return false
        if (sessionContext.schemaProvider.getSchema(entity.type.get())?.isSubtypeOf(Folder.ID) != true) return false
        val createdAt = (sessionContext.resolveProperty(entity, propertyRef(File.CreatedAt.id)) as? UnixInstant)
            ?.toEpochMilliseconds()
        if (root.createdAt != null) return createdAt == root.createdAt
        // ⚠⚠ No identity on the folder (from before `CreatedAt`): the same row, unchanged since the walk, or not the
        // share's. A folder made at the path meanwhile has a newer version, and a row with no version fails closed.
        val version = personalVersion(personalId(root.path))?.toStamp() ?: return false
        return createdAt == null && version == root.version
    }

    private fun walk(path: String): PNode? {
        val entity = sessionContext.database.getData(personalId(path), asEntity = true) as? Entity<*> ?: return null
        val isFolder = sessionContext.schemaProvider.getSchema(entity.type.get())?.isSubtypeOf(Folder.ID) == true
        val version = personalVersion(personalId(path))?.toStamp()
        val name = path.substringAfterLast('/')
        if (!isFolder) {
            // ⚠ Not stamped yet (an upload still running) is null; a read that fails throws, and the pass is tried again.
            val contentId = (sessionContext.resolveProperty(entity, propertyRef(File.ContentId.id)) as? TString)?.get()
            return PNode(
                path, name, isFolder = false, contentId = contentId.orEmpty(), version = version,
                metadata = SharedFileMetadata.ofPersonal(entity),
            )
        }
        val createdAt = (sessionContext.resolveProperty(entity, propertyRef(File.CreatedAt.id)) as? UnixInstant)
            ?.toEpochMilliseconds()
        val node = PNode(path, name, isFolder = true, contentId = "", version = version, createdAt = createdAt)
        // ⚠ No array stored is a folder nothing was ever added to; a read that fails throws.
        val children = sessionContext.resolveList(entity.getFieldValue<Data>(Folder.Fields.FILES)) ?: emptySequence()
        for (child in children) {
            val childPath = sessionContext.getDataId(child)?.let { (it as? DataId.StringDataId)?.keyValue?.get() }
                ?: pathOf(child)
                ?: continue
            val childName = childPath.substringAfterLast('/')
            // ⚠ Never published: dot-segment rows (`.` and `..`, which own no bytes, `DotSegmentPaths`) and Trash. A name
            // that merely starts with a dot (`.env`) is an ordinary file.
            if (isDotSegment(childName) || childPath == TRASH_ROOT || childPath.startsWith("$TRASH_ROOT/")) continue
            walk(childPath)?.let(node.children::add)
        }
        return node
    }

    /**
     * The realm's root row this share fills: the live folder at [SharedFile.ROOT_PARENT] whose publication names the
     * shared folder, else the lowest-id one (a share made before SL-5 has exactly one).
     */
    private fun wrapperOf(realmId: String, root: PNode, rows: Map<String, RRow>): String? {
        val roots = rows.values.filter { it.parent == SharedFile.ROOT_PARENT && it.isFolder }.sortedBy { it.fileId }
        return roots.firstOrNull { publications.of(realmId, it.fileId)?.sourcePath == root.path }?.fileId
            ?: roots.firstOrNull { it.name == root.name }?.fileId
            ?: roots.firstOrNull()?.fileId
    }

    private fun rowOf(row: Data): RRow? = RRow(
        fileId = text(row, SharedFile.Field.FILE_ID) ?: return null,
        parent = text(row, SharedFile.Field.PARENT_FILE_ID).orEmpty(),
        name = text(row, SharedFile.Field.NAME).orEmpty(),
        isFolder = files.isFolder(row),
        contentId = text(row, SharedFile.Field.CONTENT_ID).orEmpty(),
        metadata = SharedFileMetadata.ofRow(row),
        thumbnails = SharedFileThumbnails.ofRow(row),
    )

    private fun owns(realmId: String): Boolean = runCatching {
        sessionContext.database.getData(
            DataId.StringDataId.create(sessionContext.context, OwnedRealmMaster.ID, realmId),
        ) != null
    }.getOrDefault(false)

    private fun rowId(realmId: String, fileId: String): DataId =
        DataId.StringDataId.create(sessionContext.context, SharedFile.ID, SharedFile.compositeKey(realmId, fileId))

    private fun personalId(path: String): DataId = DataId.StringDataId.create(sessionContext.context, File.ID, path)

    private fun pathOf(data: Data): String? = when (data) {
        is Entity<*> -> runCatching { data.optionalFieldValue<TString>(File.Field.PATH)?.get() }.getOrNull()
        is Composite -> runCatching { data.getField<TString>(File.Field.PATH).get() }.getOrNull()
        else -> null
    }

    private fun text(row: Data, fieldId: String): String? = runCatching {
        when (row) {
            is Entity<*> -> row.getFieldValue<TString>(fieldId).get()
            is Composite -> row.getField<TString>(fieldId).get()
            else -> null
        }
    }.getOrNull()

    companion object {
        /** §3.4's derived id for a new row ([derivedSharedFileId]), which `ShareFolderIntoRealm` mints its rows with too. */
        fun derivedFileId(realmId: String, parentFileId: String, name: String, contentId: String?, taken: Set<String> = emptySet()): String =
            derivedSharedFileId(realmId, parentFileId, name, contentId, taken)

        /** A pass writes at most this many rows; the rest wait for the next cycle (§3.1, bounded batches). */
        const val MAX_WRITES_PER_PASS = 200

        /**
         * The first wait before a thumbnail class the owner did not hold is asked for again (§11.1). Short, because the
         * usual miss is an upload whose thumbnails are still on their way to the owner's relay.
         */
        const val THUMBNAIL_RETRY_MIN_MS: Long = 60_000L

        /** The longest such wait: doubling stops here. */
        const val THUMBNAIL_RETRY_MAX_MS: Long = 7 * 24 * 60 * 60_000L

        /** §3.4's domain tag ([SHARED_FILE_ID_DOMAIN]). */
        const val FILE_ID_DOMAIN = SHARED_FILE_ID_DOMAIN
    }
}
