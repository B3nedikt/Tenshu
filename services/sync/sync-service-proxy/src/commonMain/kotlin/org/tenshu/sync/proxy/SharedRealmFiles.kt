package org.tenshu.sync.proxy

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TBoolean
import org.tenshu.core.TString
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.file.shared.SharedFileMetadata
import org.tenshu.core.file.shared.SharedFileThumbnails
import org.tenshu.identity.OwnedRealmMaster
import org.tenshu.identity.RealmReclaim
import org.tenshu.identity.RealmRewrap
import org.tenshu.identity.SharedRealmMembership
import org.tenshu.core.common.util.sha256
import org.tenshu.core.common.util.toHexLower
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.SyncService
import org.tenshu.sync.common.RealmContentCopy
import org.tenshu.core.common.content.contentSegmentBytes
import org.tenshu.core.common.content.contentSegmentCount
import org.tenshu.sync.common.RevivedContent
import org.tenshu.sync.common.SemanticMergerRegistry
import org.tenshu.sync.common.ContentBlobStore
import org.tenshu.sync.common.EmitWaitResult
import org.tenshu.sync.common.ReapRemoval
import org.tenshu.core.common.util.toStamp
import org.tenshu.core.time.HybridLogicalClock

/**
 * ⭐ Deleting files from the shared realms this account owns, and making their bytes reclaimable
 * (`shared-realm-lifecycle.md` §4, phase SL-4).
 *
 * - [remove] is the **soft delete** (§4.1): an ordinary row write that moves the row, and every row under it, to
 *   [SharedFile.REMOVED_PARENT]. It travels on `/sync/push`, so entitlement and the relay's member guard apply,
 *   and readers list a row only under its current parent, so members' listings drop it.
 * - [onSyncCycle] runs the **reclaim backfill** (§4.3) beside the tick, moving each owned realm's [RealmReclaim]
 *   marker forward: describe every content (`OFF` → `WRITING`), push every row's edge (`WRITING` → `COMPLETE`), then
 *   clear the `contentId` of every deleted row, which is the first moment an edge can drop to `none` and the relay's
 *   sweep can free its bytes.
 *
 * ## ⚠⚠ The order is the safety argument
 *
 * The relay counts edges per holder, and a realm can hold one content under two rows. A deleted row keeps its
 * `contentId` until the marker is `COMPLETE`, so its edge keeps the content alive until every other row naming it
 * has an edge of its own. A device that has not yet seen `COMPLETE` therefore cannot free a twin's bytes, and a
 * realm holding a row whose content has no personal source stays `OFF` and frees nothing.
 *
 * ⚠ Owner devices only (they hold [OwnedRealmMaster]). A member's writes are refused by the relay anyway (§4.4).
 */
class SharedRealmFiles internal constructor(
    private val sessionContext: SessionContext,
    private val realmRegistry: RealmRegistry,
    /** Puts a content into the realm under `propertyId` and names every blob of it, describing nothing. */
    private val placer: suspend (contentId: String, realmId: String, propertyId: String) -> RealmContentDescribe,
    /** Describes `contentId → refs` to the realm in one request; true when every one landed. */
    private val describeAll: suspend (realmId: String, contents: Map<String, List<String>>) -> Boolean,
    /** A shared row's version: its latest write's HLC, the same on every device holding it. */
    private val rowVersion: (DataId) -> HybridLogicalClock?,
    private val copier: suspend (contentId: String, realmId: String) -> RealmContentCopy?,
    private val reviver: suspend (contentId: String, realmId: String) -> RealmContentDescribe,
    /** The scan: whether a content has a personal source (null: could not ask). */
    private val sourced: suspend (contentId: String) -> Boolean?,
    /** Whether a member on the realm's current key can open a content's manifest (SL-3's re-seal rule). */
    private val readable: suspend (contentId: String, realmId: String) -> Boolean,
    /** Waits for this pass's saves to be sealed, and says whether the emit consumer was there to seal them. */
    private val awaitEmitIdle: suspend () -> EmitWaitResult,
    private val nowMs: () -> Long,
    private val scope: CoroutineScope,
    private val passIntervalMs: Long = PASS_INTERVAL_MS,
    /** The realm row version guard every re-emit goes through (`shared-realm-lifecycle.md` §10.2, SL-5). */
    internal val publications: SharePublications = SharePublications(sessionContext) { null },
) {
    private val reclaims = RealmReclaims(sessionContext)

    /** Per realm: the contents this process described during `WRITING`, so a row saved after the scan is described too. */
    private val describedHere = mutableMapOf<String, MutableSet<String>>()

    /** Per realm: when a pass last ran, and whether this process already pushed every row's edge. */
    private val lastPassAt = mutableMapOf<String, Long>()
    /** Realms whose `WRITING` pass has run once in this process (a held-back row is then retried per interval). */
    private val heldBack = mutableSetOf<String>()

    /** Per realm: the live rows this process re-emitted with their edge during `WRITING`. */
    private val emitted = mutableMapOf<String, MutableSet<String>>()
    private val cleared = mutableSetOf<String>()

    /** Test seam: called after `WRITING` read its rows and before it re-emits them. */
    internal var beforeReEmit: ((realmId: String) -> Unit)? = null
    /** Per realm: the runtime a [caughtUp] mark was read from, and its pull count then. */
    private val pullMarks = mutableMapOf<String, Pair<RealmRuntime, Long>>()

    /** `realm/keyId` re-describes finished in this process. */
    private val redescribed = mutableSetOf<String>()

    /** `realm/fileId/version/keyCount` reaps already accepted in this process. */
    private val reaped = mutableSetOf<String>()
    private var running: Job? = null

    /**
     * ⭐ The way out of `content_freed` for a shared realm's queued block (§4.6): re-copy each freed content from the
     * personal manifest, which `PUT`s its refs back and takes them out of the relay's free queue, and return them as
     * the push's revive. Only a source the personal relay says is gone drops the block (the row stays as it was).
     *
     * ⚠⚠ Never `FreedContentResolver`. An owner holds no bytes at a shared path, so that resolver would find
     * `NoLocalBytes` and delete the row.
     */
    suspend fun reviveFor(realmId: String, freed: List<String>): Revive {
        // ⚠ A set that did not fit one push is not copied again in this process: each try re-sends every chunk.
        val asked = "$realmId/" + freed.sorted().joinToString(",")
        if (asked in overTheReviveLimit) return Revive.NotNow
        val revived = mutableListOf<RevivedContent>()
        var refs = 0
        for (contentId in freed) {
            val copied = when (val copied = reviver(contentId, realmId)) {
                is RealmContentDescribe.Described -> copied.refs
                is RealmContentDescribe.Freed -> copied.refs
                RealmContentDescribe.Unsourced -> return Revive.Unsourced
                // ⚠⚠ Not knowing is not "gone": the block stays queued and a later tick tries again.
                RealmContentDescribe.Failed -> return Revive.NotNow
            }
            refs += copied.size
            // ⚠ The relay refuses a push whose revive names more (`file-large-file-segments.md` §9, decision 2): more
            // than two freed segments of one file. The block waits for a relay that takes it.
            if (refs > MAX_REVIVE_REFS) {
                println("SharedRealmFiles -> $realmId: a revive of ${freed.size} contents names over $MAX_REVIVE_REFS refs; the block waits")
                overTheReviveLimit += asked
                return Revive.NotNow
            }
            revived += RevivedContent(contentId, copied)
        }
        return Revive.Revived(revived)
    }

    private val overTheReviveLimit = mutableSetOf<String>()

    /** What the relay takes as one push's revive, in refs (its `MAX_TOTAL_REFS_PER_REQUEST`). */
    private val MAX_REVIVE_REFS = 8_192

    /** What [reviveFor] came to. */
    sealed interface Revive {
        /** Every freed content is back: push again with these as the revive. */
        data class Revived(val contents: List<RevivedContent>) : Revive

        /** The personal relay answered that one has no source any more: the block goes, the row stays. */
        data object Unsourced : Revive

        /** A copy could not be made now (offline, a failed read or upload): the block stays queued. */
        data object NotNow : Revive
    }

    /** The realm's reclaim state, as this device holds it. */
    fun reclaimState(realmId: String): String = reclaims.stateOf(realmId)

    /**
     * Soft-deletes [fileId] of [realmId] and everything under it. Returns how many rows it wrote; 0 when this device
     * does not own the realm or holds no such row.
     *
     * ⚠⚠ The `contentId` is cleared only once the realm is `COMPLETE` (§4.1). Before that the row keeps it, and with
     * it its edge, so a row elsewhere in the realm naming the same content cannot lose its bytes.
     */
    suspend fun remove(realmId: String, fileId: String): Int = removeRows(realmId, fileId).size

    /**
     * [remove], answering the ids of the rows it wrote (the reconciler records their publications).
     *
     * ⚠⚠ With [planned] (each row's version when the caller decided, SL-5 precondition 1), a row is saved only while its
     * version is still that, re-read right before the save: the walk suspends (a manifest read per leaf in a rotated
     * realm), and another owner device's newer write can land meanwhile. A folder is soft-deleted only if every row
     * under it was, so a descendant restored meanwhile is never left live under a deleted parent.
     */
    internal suspend fun removeRows(
        realmId: String,
        fileId: String,
        /** At most this many rows; the rest (and every folder above them) wait for the caller's next call. */
        limit: Int = Int.MAX_VALUE,
        /** Asked right before each save: false stops the walk (the caller's source changed while it suspended). */
        stillCurrent: () -> Boolean = { true },
        planned: ((fileId: String) -> org.tenshu.core.common.util.HlcStamp?)? = null,
    ): List<String> {
        if (!owns(realmId)) return emptyList()
        val root = row(realmId, fileId) ?: return emptyList()
        val clear = reclaims.stateOf(realmId) == RealmReclaim.State.COMPLETE
        // Only a rotated realm has members a write could tell about a file they were never sent.
        val rotated = realmRegistry.runtimeFor(realmId)?.context?.historicalDerivedKeys?.isNotEmpty() == true
        val written = mutableListOf<String>()
        val visited = mutableSetOf<String>()
        /** Whether [row] and everything under it is deleted; false when a row moved on or SL-3 holds one back. */
        suspend fun walk(row: Data): Boolean {
            val id = text(row, SharedFile.Field.FILE_ID) ?: return true
            if (!visited.add(id)) return true
            if (bool(row, SharedFile.Field.IS_FOLDER) == true) {
                var all = true
                for (child in liveChildren(realmId, id)) all = walk(child) && all
                if (!all) return false
            }
            // ⚠⚠ A leaf no member on the current key can open is not written (SL-3, §5.6): saving it now would send its
            // name to people invited since a rotation, who were never sent the file. It stays as it was (§10.2), and so
            // does every folder above it: a deleted parent would leave it live where no walk from the root reaches it,
            // so neither the re-seal pass nor the reap ever finds it, and the folders' deletes would go out by name.
            val contentId = contentOf(row)
            if (rotated && contentId != null && !readable(contentId, realmId)) return false
            if (written.size >= limit) return false
            if (!stillCurrent()) return false
            val current = row(realmId, id) ?: return false
            // ⚠⚠ A folder goes only once nothing is live under it, read now: a child that arrived, or one deleted above and
            // restored by another owner device, while the walk suspended (a manifest read) would be left live under a
            // deleted parent, where no walk from the root reaches it.
            if (bool(row, SharedFile.Field.IS_FOLDER) == true && liveChildren(realmId, id).isNotEmpty()) return false
            if (planned != null && publications.versionOf(rowIdOf(realmId, id)) != planned(id)) return false
            save(current, parent = SharedFile.REMOVED_PARENT, clearContent = clear)
            written += id
            return true
        }
        walk(root)
        return written
    }

    /**
     * Puts a soft-deleted leaf back under [parentFileId], naming [contentId] (`shared-realm-lifecycle.md` §3.5, §4.6):
     * the same row, so members see the file they had. Returns whether it wrote.
     *
     * ⚠ The content is copied first (R3). If the relay already freed it, the copy puts the bytes back and the
     * describe is refused; the row's push then meets `content_freed` and revives it ([reviveFor]).
     */
    suspend fun restore(realmId: String, fileId: String, parentFileId: String, contentId: String): Boolean {
        if (!owns(realmId)) return false
        val row = row(realmId, fileId) ?: return false
        if (bool(row, SharedFile.Field.IS_FOLDER) != false) return false
        val copy = copier(contentId, realmId) ?: return false
        // ⚠ Described only where its row will push an edge, before the row is written (R3).
        val reclaiming = RealmReclaim.State.emitsEdges(reclaims.stateOf(realmId))
        val contents = mapOf(contentId to copy.refs) + copy.segments.associate { it.contentId to it.refs }
        if (reclaiming && !describeAll(realmId, contents)) return false
        // ⚠⚠ The size says whether the row names segments (`file-large-file-segments.md` §11.10): the index's for
        // segmented content, and never one over the cut for content that is one object.
        val was = SharedFileMetadata.ofRow(row)
        val wasSize = was.size
        val size = copy.segmentedSize
            ?: wasSize?.takeIf { contentSegmentCount(it, sessionContext.context.contentSegmentBytes()) == 0 }
        // ⚠ Without its thumbnails: the relay may have freed them with the deleted row's edges, and a regenerable edge
        // naming a freed one would clear it with no bytes behind it. The reconciler places them again.
        sessionContext.saveData(rebuiltEntity(row, rebuilt(row, parent = parentFileId, contentId = contentId), emptySet(), was.copy(size = size)))
        return true
    }

    /** `(realmId, fileId)` of every live file named [name] in the registered realms this account owns. */
    fun liveFilesNamed(name: String): List<Pair<String, String>> =
        realmRegistry.sharedRuntimesWithRelay().map { it.context.ownerId }.filter(::owns).flatMap { realmId ->
            allRows(realmId)
                .filter {
                    text(it, SharedFile.Field.NAME) == name &&
                        bool(it, SharedFile.Field.IS_FOLDER) == false &&
                        text(it, SharedFile.Field.PARENT_FILE_ID) != SharedFile.REMOVED_PARENT
                }
                .mapNotNull { row -> text(row, SharedFile.Field.FILE_ID)?.let { realmId to it } }
        }

    /** From the sync cycle; never blocks it. */
    fun onSyncCycle() {
        if (running?.isActive == true) return
        running = scope.launch {
            try {
                passAll()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                println("SharedRealmFiles -> reclaim pass failed (the next cycle retries): ${e.message}")
            }
        }
    }

    /** One pass over every owned realm. Internal so a test can run it to completion. */
    internal suspend fun passAll() {
        for (runtime in realmRegistry.sharedRuntimesWithRelay()) {
            val realmId = runtime.context.ownerId
            if (!owns(realmId)) continue
            pass(realmId)
        }
    }

    /** Moves [realmId] as far forward as it can go now. */
    internal suspend fun pass(realmId: String) {
        when (reclaims.stateOf(realmId)) {
            RealmReclaim.State.OFF -> if (caughtUp(realmId) && due(realmId)) describeAll(realmId)
            RealmReclaim.State.WRITING -> if (caughtUp(realmId)) pushEdges(realmId)
            // ⚠⚠ Gated too: a device behind on the realm could clear a row another owner device has since restored.
            RealmReclaim.State.COMPLETE -> if (caughtUp(realmId)) {
                redescribeAfterRotation(realmId)
                clearRemoved(realmId)
            }
        }
    }

    /**
     * ⚠⚠ Whether a complete pull of [realmId] has started since this process first looked at it. The backfill reads
     * "every row" from this device's store, and a device still catching up on the realm would miss rows: it could
     * describe too little, push too few edges, and move the marker on while a legacy twin it never saw has none.
     */
    private fun caughtUp(realmId: String): Boolean {
        val runtime = realmRegistry.runtimeFor(realmId) ?: return false
        // ⚠⚠ The mark names the runtime it was read from (the review of SL-8's D9/D12): a realm that re-registers gets a
        // runtime whose count starts again at 0, and a count kept from the old one would hold the backfill back until the
        // new one had pulled as often again. A new runtime takes a fresh mark.
        val mark = pullMarks[realmId]?.takeIf { it.first === runtime } ?: run {
            pullMarks[realmId] = runtime to runtime.pulls.observe()
            return false
        }
        return runtime.pulls.completeSince(mark.second)
    }

    private fun due(realmId: String): Boolean {
        val last = lastPassAt[realmId]
        val now = nowMs()
        if (last != null && now - last in 0 until passIntervalMs) return false
        lastPassAt[realmId] = now
        return true
    }

    /**
     * §4.3 steps 1 and 2. Every content a live row names must have a personal source and be described; one that
     * cannot be keeps the realm `OFF`. A deleted row whose content no live row names and nothing can describe is
     * cleared at once, which is safe because no edge in this realm can name it.
     */
    private suspend fun describeAll(realmId: String) {
        val live = allRows(realmId).filter {
            bool(it, SharedFile.Field.IS_FOLDER) == false && text(it, SharedFile.Field.PARENT_FILE_ID) != SharedFile.REMOVED_PARENT
        }
        val liveContents = live.mapNotNull { contentOf(it) }.toSet()
        // ⚠⚠ Scan everything before describing anything (§4.3 step 1). A realm left `OFF` holding descriptions with no
        // edge is what a relay's first armed sweep seeds onto the clock, which would free those files T later.
        for (contentId in liveContents) {
            when (sourced(contentId)) {
                true -> Unit
                false -> {
                    println("SharedRealmFiles -> $realmId keeps reclamation off: a shared file has no personal source")
                    return
                }
                null -> return
            }
        }
        // ⚠ Deleted rows are neither described nor written: none will push an edge, and a write would send its name to
        // members invited since a rotation. Their content leaks unless a live row names it (§10.2).
        val placed = mutableMapOf<String, List<String>>()
        for (contentId in liveContents) {
            when (val result = placer(contentId, realmId, SharedFile.DATA_PROPERTY_ID)) {
                is RealmContentDescribe.Described, is RealmContentDescribe.Freed -> placed += result.contentsOf(contentId)
                // A source that went away since the scan, or a failure: the next pass starts again.
                RealmContentDescribe.Unsourced, RealmContentDescribe.Failed -> return
            }
        }
        // ⚠ A thumbnail is best effort and never keeps the realm `OFF`: one that cannot be placed is left out of its
        // row's slot when [pushEdges] re-emits the row, so no edge ever names it (`drive-shared-placements.md` §11.3).
        placed += placeThumbnails(realmId, live)
        // ⚠⚠ One request, which the relay writes in one transaction, right before edges turn on.
        if (!describeAll(realmId, placed)) return
        describedHere.getOrPut(realmId) { mutableSetOf() } += placed.keys
        reclaims.advance(realmId, RealmReclaim.State.WRITING)
        pushEdges(realmId)
    }

    /**
     * §4.3 steps 3 and 4. Re-emits every row naming content, now with its edge, and moves to `COMPLETE` once this
     * realm's outbound queue is empty: every edge has landed on the relay.
     *
     * ⚠⚠ Empty, not "these blocks left": any block queued since also carries its edge (the marker is past `OFF`),
     * and a queue that never empties (a lapsed share) keeps the realm here, where deletes still keep their content.
     */
    private suspend fun pushEdges(realmId: String) {
        val sent = emitted.getOrPut(realmId) { mutableSetOf() }
        val pending = allRows(realmId).filter {
            bool(it, SharedFile.Field.IS_FOLDER) == false &&
                text(it, SharedFile.Field.PARENT_FILE_ID) != SharedFile.REMOVED_PARENT &&
                contentOf(it) != null &&
                text(it, SharedFile.Field.FILE_ID) !in sent
        }
        if (pending.isNotEmpty()) {
            // ⚠ A row held back is asked about again once per interval, not on every cycle.
            if (realmId in heldBack && !due(realmId)) return
            heldBack += realmId
            // ⚠⚠ Described before its edge goes out (§10.2, SL-4's residual for SL-5): a row saved after this realm's scan,
            // or a pass resumed after a restart, names content no description in this process covered. An edge with no
            // description pauses the realm's byte drain for good.
            val described = describedHere.getOrPut(realmId) { mutableSetOf() }
            val owed = pending.mapNotNull { contentOf(it) }.filter { it !in described }.toSet()
            val owedThumbnails = pending.filter { row ->
                sharedThumbnailContents(row, contentOf(row)).keys.any { it !in described }
            }
            if (owed.isNotEmpty() || owedThumbnails.isNotEmpty()) {
                val placed = mutableMapOf<String, List<String>>()
                for (contentId in owed) {
                    when (val result = placer(contentId, realmId, SharedFile.DATA_PROPERTY_ID)) {
                        is RealmContentDescribe.Described, is RealmContentDescribe.Freed -> placed += result.contentsOf(contentId)
                        // A row whose content cannot be described now is not re-emitted now.
                        RealmContentDescribe.Unsourced, RealmContentDescribe.Failed -> Unit
                    }
                }
                placed += placeThumbnails(realmId, owedThumbnails, skip = described)
                if (!describeAll(realmId, placed)) return
                described += placed.keys
            }
            beforeReEmit?.invoke(realmId)
            val before = mutableMapOf<String, org.tenshu.core.common.util.HlcStamp?>()
            for (planned in pending) {
                val fileId = text(planned, SharedFile.Field.FILE_ID) ?: continue
                val id = rowIdOf(realmId, fileId)
                // ⚠⚠ The row as stored now, never as it was read (§10.2, SL-5 precondition 1): the reads above suspend, and
                // re-saving what this device read earlier would go out at a fresh HLC over a newer write it already holds.
                val seen = publications.versionOf(id)
                val row = row(realmId, fileId) ?: continue
                if (text(row, SharedFile.Field.PARENT_FILE_ID) == SharedFile.REMOVED_PARENT) continue
                val contentId = contentOf(row) ?: continue
                if (contentId !in described) continue
                // ⚠⚠ Only a row its publication explains: re-sending another device's unexplained change would make it
                // this device's own last write (SL-5, `SharePublications.authoredHere`). It waits for the publication.
                if (!publications.mayReSend(realmId, fileId, id)) continue
                // ⚠⚠ Only a row a member on the current key can open (SL-3, §5.6): re-emitting the rest would send their
                // names to people invited since a rotation, which SL-3's re-seal pass holds back on purpose.
                if (!readable(contentId, realmId)) continue
                // ⚠⚠ And still that row once the manifest read above returned: it suspends, and a write can land meanwhile.
                if (publications.versionOf(id) != seen) continue
                // ⚠⚠ Only the thumbnails described above stay listed: the re-emit pushes an edge for each listed one.
                val thumbnails = SharedFileThumbnails.ofRow(row)
                    .filterTo(mutableSetOf()) { sharedThumbnailContentId(contentId, it) in described }
                sessionContext.saveData(rebuiltEntity(row, rebuilt(row), thumbnails))
                before[fileId] = seen
                sent += fileId
            }
            // ⚠ Queued before the queue is read, or an emit still in flight would read as "every edge landed".
            // ⚠⚠ A wait that returned because the consumer is gone queued nothing: no edge is recorded as
            // sent, so the next pass re-emits these rows, and the realm does not move on without them.
            if (awaitEmitIdle() == EmitWaitResult.ConsumerGone) {
                sent -= before.keys
                println("SharedRealmFiles -> $realmId: the emit consumer is gone; ${before.size} edge(s) go again on a later pass")
                return
            }
            // The re-emit pushed the row's edge: its publication says so, and names the new write.
            before.forEach { (fileId, seen) ->
                publications.noteReSent(rowIdOf(realmId, fileId), seen)
                publications.carryForward(realmId, fileId, rowIdOf(realmId, fileId), seen, edged = true)
            }
            return
        }
        if (queuedBlocks(realmId) > 0) return
        if (reclaims.advance(realmId, RealmReclaim.State.COMPLETE)) {
            println("SharedRealmFiles -> $realmId reclaims deleted files' bytes from now on")
        }
        clearRemoved(realmId)
    }

    /** Clears the `contentId` of every deleted row, once per process per realm and after each new delete (§4.3 step 4). */
    /**
     * ⭐ Describes every live content again once SL-3's re-seal pass has finished under the realm's current key
     * (`shared-realm-lifecycle.md` §5.6), so each key-scoped manifest copy it wrote joins its content's description and
     * is freed with it. A describe replaces the content's ref set, and nothing else would describe it again.
     *
     * Once per process per key: `RealmRewrap` names the key a finished pass re-sealed under.
     */
    private suspend fun redescribeAfterRotation(realmId: String) {
        val keyId = currentKeyId(realmId) ?: return
        if (rewrapKeyId(realmId) != keyId || "$realmId/$keyId" in redescribed) return
        val live = allRows(realmId)
            .filter { bool(it, SharedFile.Field.IS_FOLDER) == false && text(it, SharedFile.Field.PARENT_FILE_ID) != SharedFile.REMOVED_PARENT }
        // ⚠ A listed thumbnail is described content too: its key-scoped copies join its description the same way.
        val contents = live.mapNotNull { contentOf(it) }.associateWith { SharedFile.DATA_PROPERTY_ID } +
            live.flatMap { sharedThumbnailContents(it, contentOf(it)).entries }.associate { it.key to it.value }
        val placed = mutableMapOf<String, List<String>>()
        for ((contentId, propertyId) in contents) {
            when (val result = placer(contentId, realmId, propertyId)) {
                is RealmContentDescribe.Described, is RealmContentDescribe.Freed -> placed += result.contentsOf(contentId)
                RealmContentDescribe.Unsourced -> Unit
                RealmContentDescribe.Failed -> return
            }
        }
        if (describeAll(realmId, placed)) redescribed += "$realmId/$keyId"
    }

    /** `sha256` of this device's wrapped realm key, as `RealmRewrap` and `RealmKeyGeneration` name a key. */
    private fun currentKeyId(realmId: String): String? = runCatching {
        val membership = sessionContext.database.getData(
            DataId.StringDataId.create(sessionContext.context, SharedRealmMembership.ID, realmId),
        ) as? SharedRealmMembership ?: return null
        sha256(membership.wrappedMasterKey.get()).toHexLower()
    }.getOrNull()

    private fun rewrapKeyId(realmId: String): String? = runCatching {
        (sessionContext.database.getData(
            DataId.StringDataId.create(sessionContext.context, RealmRewrap.ID, realmId),
        ) as? RealmRewrap)?.keyId?.get()
    }.getOrNull()

    /**
     * ⭐ §4.3 step 4: drops every edge a deleted row still holds, which is the first moment its content can lose its last
     * edge. Once per interval, because another owner device may have deleted a row before it saw `COMPLETE`.
     *
     * ⚠⚠ **Through the relay's reap, never a row write.** A deleted row re-saved after a rotation would go out under the
     * new key and hand its name to everyone invited since (§10.2); the reap names only opaque holder ids. It covers the
     * row's current name and each pre-rotation one: a rotation renames every holder at the relay (holder names and
     * property tags derive from the realm's volume key), so a row deleted after one also left edges under its old names.
     *
     * ⚠⚠ Deleted rows only. A live row's old name may be its content's only edge (a row SL-3's re-seal pass never
     * re-emitted), and dropping it would free a file members still open. A deleted row keeps nothing alive by design:
     * every live row naming the same content pushed its own edge before the marker reached `COMPLETE`.
     */
    private suspend fun clearRemoved(realmId: String) {
        if (realmId in cleared && !due(realmId)) return
        // ⚠⚠ Not while anything of this realm is still queued: the delete itself, or a twin's push, may not have landed,
        // and the reap does not wait for the queue (a lapsed share answers `402` to pushes, never to a reap).
        if (queuedBlocks(realmId) > 0) return
        val runtime = realmRegistry.runtimeFor(realmId) ?: return
        val store = runtime.contentBlobStore ?: return
        val keys = (listOf(runtime.context.derivedKeys) + runtime.context.historicalDerivedKeys)
            .map { WireEntityId.keyFor(it.sharedVolumeKey) }
        val removals = mutableListOf<ReapRemoval>()
        val done = mutableListOf<String>()
        for (row in allRows(realmId)) {
            if (bool(row, SharedFile.Field.IS_FOLDER) != false) continue
            if (text(row, SharedFile.Field.PARENT_FILE_ID) != SharedFile.REMOVED_PARENT) continue
            val fileId = text(row, SharedFile.Field.FILE_ID) ?: continue
            val id = DataId.StringDataId.create(sessionContext.context, SharedFile.ID, SharedFile.compositeKey(realmId, fileId))
            // ⚠⚠ Stamped with the deleted row's own version, never this device's clock: every device then sends the same
            // (holder, T), and any later restore of the row is necessarily above it, so a reap can never drop the
            // restored row's edge. A row with no version here (deleted before a rotation and never written since) is
            // left alone: a leak, never a loss.
            val version = rowVersion(id) ?: continue
            val stamp = version.toStamp().encode()
            val memo = "$realmId/$fileId/$stamp/${keys.size}"
            if (memo in reaped) continue
            keys.forEach { key -> removals += ReapRemoval(holder = WireEntityId.of(id, key), hlc = stamp) }
            done += memo
        }
        if (removals.isNotEmpty()) {
            // ⚠ Recorded only once accepted, so a failed reap is asked again next interval. Idempotent at the relay.
            if (!removals.chunked(ContentBlobStore.MAX_REAP_BATCH).all { store.reapRemovals(it) }) return
            reaped += done
        }
        cleared += realmId
    }

    private fun owns(realmId: String): Boolean = runCatching {
        sessionContext.database.getData(
            DataId.StringDataId.create(sessionContext.context, OwnedRealmMaster.ID, realmId),
        ) != null
    }.getOrDefault(false)

    internal fun queuedBlockCount(realmId: String): Int = queuedBlocks(realmId)

    private fun queuedBlocks(realmId: String): Int {
        val queue = ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(
                context = sessionContext.context,
                type = SyncBlock.ID,
                relationId = RealmRegistry.pendingBlocksRelationId(SyncService.Collections.PENDING_BLOCKS, realmId),
            ),
            isEntity = false,
            elementSchemaId = SyncBlock.ID,
        )
        return sessionContext.database.getArrayData(queue)?.toList()?.size ?: 0
    }

    private fun rowIdOf(realmId: String, fileId: String): DataId =
        DataId.StringDataId.create(sessionContext.context, SharedFile.ID, SharedFile.compositeKey(realmId, fileId))

    /** Every row of [realmId] this device holds ([allRows]), for the reconciler. */
    internal fun allRowsOf(realmId: String): List<Data> = allRows(realmId)

    internal fun isFolder(row: Data): Boolean = bool(row, SharedFile.Field.IS_FOLDER) == true

    private fun row(realmId: String, fileId: String): Data? = sessionContext.database.getData(
        DataId.StringDataId.create(sessionContext.context, SharedFile.ID, SharedFile.compositeKey(realmId, fileId)),
        asEntity = true,
    )

    /**
     * Every row of [realmId] this device holds, reached from the realm root and from the deleted rows' sentinel
     * parent. ⚠ The children arrays never lose a member, so walking them unfiltered also reaches a row moved away.
     */
    private fun allRows(realmId: String): List<Data> {
        val visited = mutableSetOf<String>()
        val out = mutableListOf<Data>()
        fun walk(parent: String) {
            children(realmId, parent).forEach { child ->
                val id = text(child, SharedFile.Field.FILE_ID) ?: return@forEach
                if (!visited.add(id)) return@forEach
                row(realmId, id)?.let(out::add)
                walk(id)
            }
        }
        walk(SharedFile.ROOT_PARENT)
        walk(SharedFile.REMOVED_PARENT)
        return out
    }

    private fun liveChildren(realmId: String, parent: String): List<Data> =
        children(realmId, parent)
            .filter { text(it, SharedFile.Field.PARENT_FILE_ID) == parent }
            .mapNotNull { child -> text(child, SharedFile.Field.FILE_ID)?.let { row(realmId, it) } }

    private fun children(realmId: String, parent: String): List<Data> {
        val ref = ArrayDatabaseReference(
            arrayId = DataId.EntityPropertyDataId.create(
                context = sessionContext.context,
                type = TList.ID,
                parentEntity = DataId.StringDataId.create(
                    sessionContext.context, SharedFile.ID, SharedFile.compositeKey(realmId, parent),
                ),
                propertyId = SharedFile.CHILDREN_RELATION_ID,
            ),
            isEntity = false,
            elementSchemaId = SharedFile.ID,
        )
        return sessionContext.getArrayData(ref)?.toList().orEmpty()
    }

    private fun save(row: Data, parent: String, clearContent: Boolean) {
        sessionContext.saveData(
            rebuiltEntity(
                row, rebuilt(row, parent = parent, contentId = if (clearContent) "" else null),
                thumbnails = if (clearContent) emptySet() else null,
            ),
        )
    }

    /**
     * Places every thumbnail [rows] list that is not in [skip], under its own property (`drive-shared-placements.md`
     * §11.2). ⚠ Best effort: one that cannot be placed now is left out of the answer, and the caller keeps it out of
     * the row's slot.
     */
    private suspend fun placeThumbnails(realmId: String, rows: List<Data>, skip: Set<String> = emptySet()): Map<String, List<String>> {
        val placed = mutableMapOf<String, List<String>>()
        for (row in rows) {
            for ((thumbnailId, propertyId) in sharedThumbnailContents(row, contentOf(row))) {
                if (thumbnailId in skip || thumbnailId in placed) continue
                when (val result = placer(thumbnailId, realmId, propertyId)) {
                    is RealmContentDescribe.Described -> placed[thumbnailId] = result.refs
                    is RealmContentDescribe.Freed -> placed[thumbnailId] = result.refs
                    RealmContentDescribe.Unsourced, RealmContentDescribe.Failed -> Unit
                }
            }
        }
        return placed
    }

    /**
     * [composite] as a row to save, keeping [row]'s size and date (`drive-shared-placements.md` §4.3) and, unless
     * [thumbnails] says otherwise, the thumbnail classes it lists (§11.3).
     * ⚠⚠ A save replaces the stored row, slots included: a rebuild that dropped them would leave members a file with
     * no size until the owner next changed it, and drop its thumbnails' edges.
     */
    private fun rebuiltEntity(
        row: Data,
        composite: SharedFile,
        thumbnails: Set<String>? = null,
        metadata: SharedFileMetadata = SharedFileMetadata.ofRow(row),
    ): Entity<SharedFile> =
        Entity.create(sessionContext.context, composite) {
            metadata.applyTo(this)
            SharedFileThumbnails.applyTo(this, thumbnails ?: SharedFileThumbnails.ofRow(row))
        }

    private fun rebuilt(row: Data, parent: String? = null, contentId: String? = null): SharedFile = SharedFile.create(
        context = sessionContext.context,
        realmId = text(row, SharedFile.Field.REALM_ID).orEmpty(),
        fileId = text(row, SharedFile.Field.FILE_ID).orEmpty(),
        parentFileId = parent ?: text(row, SharedFile.Field.PARENT_FILE_ID).orEmpty(),
        name = text(row, SharedFile.Field.NAME).orEmpty(),
        isFolder = bool(row, SharedFile.Field.IS_FOLDER) ?: false,
        contentId = contentId ?: text(row, SharedFile.Field.CONTENT_ID).orEmpty(),
    )

    private fun contentOf(row: Data): String? = text(row, SharedFile.Field.CONTENT_ID)?.takeIf { it.isNotBlank() }

    private fun text(row: Data, fieldId: String): String? = runCatching {
        when (row) {
            is Entity<*> -> row.getFieldValue<TString>(fieldId).get()
            is Composite -> row.getField<TString>(fieldId).get()
            else -> null
        }
    }.getOrNull()

    private fun bool(row: Data, fieldId: String): Boolean? = runCatching {
        when (row) {
            is Entity<*> -> row.getFieldValue<TBoolean>(fieldId).get()
            is Composite -> row.getField<TBoolean>(fieldId).get()
            else -> null
        }
    }.getOrNull()

    companion object {
        /** How often an `OFF` realm is asked again whether every content can be described. */
        const val PASS_INTERVAL_MS: Long = 10 * 60_000L
    }
}

/** Registers the reclaim marker's merger and [SharedRealmFiles] on the sync cycle. Outside `initSyncService`, which D8 will not dex larger. */
internal fun SessionContext.installSharedRealmFiles(
    scheduler: SyncScheduler,
    realmRegistry: RealmRegistry,
    syncObserver: SyncObserver,
    mergerRegistry: SemanticMergerRegistry,
    nowMs: () -> Long,
    scope: CoroutineScope,
    liveFolders: Boolean = true,
) {
    mergerRegistry.register(RealmReclaimMerger())
    mergerRegistry.register(SharePublicationMerger())
    if (realmRegistry.sharedRealmFiles != null) return
    val publications = SharePublications(this, syncObserver::sharedRowVersion)
    val files = SharedRealmFiles(
        sessionContext = this,
        realmRegistry = realmRegistry,
        placer = syncObserver::placeRealmContent,
        describeAll = syncObserver::describeAllInRealm,
        rowVersion = syncObserver::rowVersion,
        copier = { contentId, realmId -> syncObserver.copyContentOrSegmentsToRealm(contentId, realmId, SharedFile.DATA_PROPERTY_ID) },
        reviver = syncObserver::reviveRealmContent,
        sourced = syncObserver::hasPersonalSource,
        readable = syncObserver::readableUnderCurrentKey,
        awaitEmitIdle = syncObserver::awaitEmitIdleResult,
        nowMs = nowMs,
        scope = scope,
        publications = publications,
    )
    realmRegistry.sharedRealmFiles = files
    realmRegistry.queuedBlockCount = files::queuedBlockCount
    scheduler.addSyncCycleHook { files.onSyncCycle() }
    if (!liveFolders) return
    // ⭐ SL-5: the live folder (`shared-realm-lifecycle.md` §3).
    // Writes through the proxy caller: its `SharedFile` rows are USER saves the engine's `SyncObserver`,
    // on the proxy registry, seals on the engine's part.
    val reconciler = ShareReconciler(
        sessionContext = proxy.caller,
        realmRegistry = realmRegistry,
        files = files,
        publications = publications,
        placer = { contentId, realmId, propertyId -> syncObserver.reconcileRealmContent(contentId, realmId, propertyId) },
        thumbnailPlacer = { contentId, realmId, propertyId ->
            syncObserver.reconcileRealmContent(contentId, realmId, propertyId, rewriteChunks = true)
        },
        describeAll = syncObserver::describeAllInRealm,
        readable = syncObserver::readableUnderCurrentKey,
        personalVersion = syncObserver::personalVersionOf,
        personalDeletionPoint = syncObserver::personalDeletionPointOf,
        awaitEmitIdle = syncObserver::awaitEmitIdleResult,
        sealsUnderCurrentKey = syncObserver::sealsUnderCurrentKey,
        scope = scope,
        nowMs = nowMs,
    )
    realmRegistry.shareReconciler = reconciler
    scheduler.addSyncCycleHook { reconciler.onSyncCycle() }
}
