package org.tenshu.file.proxy

import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.util.compare
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.entity.getDataIdHash
import org.tenshu.core.entity.get
import org.tenshu.core.file.CreatedAt
import org.tenshu.core.file.File
import org.tenshu.core.file.Folder
import org.tenshu.core.file.LastModifiedAt
import org.tenshu.core.file.Size
import org.tenshu.core.common.proxy.DELETE_CASCADE_SLICE_TIME
import org.tenshu.core.time.HybridLogicalClock
import org.tenshu.file.impl.deleteBytesOfRow
import org.tenshu.sync.common.SemanticMerger
import org.tenshu.sync.common.SubtreeReapOrdering
import org.tenshu.sync.common.resolveListField
import kotlin.time.TimeSource

class FolderMerger(
    /**
     * Where a reaped leaf's plaintext lives ([reapMembersDeletedAt]). `null` leaves the bytes behind —
     * kept only for the merge-only callers (tests, the JS runtime, whose bytes are not in a
     * `FileDatabase`); every proxy passes its bound one, as `DeletedFolderSubtreeReaper` gets it.
     */
    private val fileDatabase: FileDatabase? = null,
) : SemanticMerger {
    override val typeId: String = Folder.ID

    override fun merge(sessionContext: SessionContext, existing: Data, incoming: Data): Data {
        val existingFiles = sessionContext.resolveListField(existing, Folder.Fields.FILES)
            .filterIsInstance<File>()
        val incomingFiles = sessionContext.resolveListField(incoming, Folder.Fields.FILES)
            .filterIsInstance<File>()

        val mergedFilesMap = mutableMapOf<String, File>()

        existingFiles.forEach { mergedFilesMap[getPath(it)] = it }
        incomingFiles.forEach { file ->
            val path = getPath(file)
            val existingFile = mergedFilesMap[path]
            if (existingFile == null) {
                mergedFilesMap[path] = file
            } else {
                if (getLastModified(file) > getLastModified(existingFile)) {
                    mergedFilesMap[path] = file
                }
            }
        }

        return Entity.create<Folder>(
            context = sessionContext.context,
            composite = Folder.create(
                context = sessionContext.context,
                path = getPath(incoming),
                files = mergedFilesMap.values.toList(),
            ),
        ) {
            set(File.Size, getFileSize(incoming))
            set(File.LastModifiedAt, maxOf(getLastModified(existing), getLastModified(incoming)))
            // createdAt is immutable: keep the EARLIEST creation time across the
            // two folder states (a later device re-creating the same folder must
            // not move the creation date forward). Absent on legacy folders.
            listOfNotNull(getCreatedAt(existing), getCreatedAt(incoming)).minOrNull()
                ?.let { set(File.CreatedAt, it) }
        }
    }

    /**
     * Drop children whose entity is dead (tombstoned and gone from the store) — the
     * removal semantics [merge]'s union cannot express. See
     * [SemanticMerger.purgeDeadMembers] for the failure this closes: without it a peer
     * that writes to a folder before it learns one of the folder's children was deleted
     * re-adds that child, and the row lists forever pointing at nothing.
     *
     * ⚠ A child's `DataId` is keyed under `File.ID` whatever its concrete type —
     * `Folder` is a subtype and `DeleteFileImplementation` tombstones both under
     * `File.ID`, so one lookup covers files and subfolders alike.
     *
     * Returns [data] untouched when nothing is dead, which is the overwhelmingly common
     * case: rebuilding is not free, and the rebuild keeps only the three value
     * properties [merge] itself keeps.
     */
    override fun purgeDeadMembers(
        sessionContext: SessionContext,
        data: Data,
        isDead: (DataId) -> Boolean,
    ): Data {
        val files = sessionContext.resolveListField(data, Folder.Fields.FILES)
            .filterIsInstance<File>()
        if (files.isEmpty()) return data

        val live = files.filterNot { child ->
            isDead(
                DataId.StringDataId.create(
                    context = sessionContext.context,
                    type = File.ID,
                    keyValue = getPath(child),
                )
            )
        }
        if (live.size == files.size) return data

        return Entity.create<Folder>(
            context = sessionContext.context,
            composite = Folder.create(
                context = sessionContext.context,
                path = getPath(data),
                files = live,
            ),
        ) {
            set(File.Size, getFileSize(data))
            set(File.LastModifiedAt, getLastModified(data))
            getCreatedAt(data)?.let { set(File.CreatedAt, it) }
        }
    }

    /**
     * The folder was deleted at [point] and re-created after it: reap what it held at [point].
     *
     * Per member of the stored `FILES` list, by its version on this device ([SubtreeReapOrdering.versionOf]):
     *  - **≤ [point]** — written before the delete. Its reap point is recorded first (so a re-delivered
     *    block for it at or below [point] is refused for good), it leaves the list, and its row is
     *    deleted; for a subfolder, `DeletedFolderSubtreeReaper` then reaps its subtree at the same point.
     *  - **> [point]** — written after the delete: kept. A kept subfolder is walked the same way, since a
     *    re-created subfolder can still list members from before the delete.
     *  - **no version** (a placeholder: listed, but its own block not yet applied) — **kept**. ⚠⚠ Unlike
     *    a deleted folder's reap, a placeholder here is as likely a member of the *new* folder whose block
     *    has not arrived (a joiner backfills newest first, so a folder's latest listing precedes its
     *    children's blocks), and reaping it would hide a file created after the delete. If its block is
     *    from before the delete, the ingest gate refuses it by this folder's tombstone
     *    (`SyncProcessor.diedWithAContainer`).
     *
     * Reads and edits the list row in place, at the database level: the folder row itself is not
     * rewritten, so nothing is emitted (ingest-side work, like the rest of the tombstone path).
     */
    override fun reapMembersDeletedAt(
        sessionContext: SessionContext,
        data: Data,
        point: HybridLogicalClock,
        ordering: SubtreeReapOrdering,
    ) {
        val folderId = sessionContext.getDataId(data) as? DataId.EntityDataId ?: return
        reapUnder(sessionContext, folderId, point, ordering)
    }

    /**
     * [reapMembersDeletedAt] in bounded slices: the same members, by the same rules, each slice at most
     * [maxRows] units — a member examined, a member deleted, or a row of the subtree that delete would
     * cascade through.
     *
     * ⚠⚠ Two costs, both bounded here. A re-created folder can hold thousands of **survivors** (the new
     * copy's members), each examined for its version; and an old subfolder's delete cascades through
     * its whole subtree in `DeletedFolderSubtreeReaper`. Run whole inside the tombstone's transaction,
     * either one ran past the iOS replica's `HOLD_MAX`. A reaped subfolder's subtree is therefore drained
     * ahead of its delete ([SessionContext.drainDeleteCascadeSlice]), within this slice's budget.
     *
     * ⚠ The cursor resumes each folder **after the last survivor's hash**, not at a position: between
     * slices a peer's write may remove a member above it, which would shift a position and skip one. A
     * survivor that has gone since restarts that folder from the top, which only costs a rescan.
     *
     * ⚠⚠ And at most [DELETE_CASCADE_SLICE_TIME], once something is reaped: a reaped file's delete
     * deletes its whole history too, which no row count here sees (`StagedDeleteCascade.drainAhead`).
     */
    override fun reapMembersDeletedAtSlice(
        sessionContext: SessionContext,
        data: Data,
        point: HybridLogicalClock,
        ordering: SubtreeReapOrdering,
        maxRows: Int,
        cursor: Any?,
    ): Any? {
        val folderId = sessionContext.getDataId(data) as? DataId.EntityDataId ?: return null
        val frames = (cursor as? ReapCursor)?.frames ?: ArrayDeque<ReapFrame>().apply { add(ReapFrame(folderId)) }
        var left = maxRows
        val deadline = TimeSource.Monotonic.markNow() + DELETE_CASCADE_SLICE_TIME
        while (frames.isNotEmpty()) {
            if (left <= 0) return ReapCursor(frames)
            val frame = frames.last()
            val listRef = listRefOf(sessionContext, frame.folderId)
            val hashes = runCatching { sessionContext.database.getArrayMemberHashes(listRef) }.getOrNull()
            if (hashes == null) {
                // No list row (a leaf), or a store without hash lists: the unbounded walk, as before.
                reapUnder(sessionContext, frame.folderId, point, ordering)
                frames.removeLast()
                continue
            }
            val start = frame.anchor.resumeIndex(hashes)
            if (start >= hashes.size) {
                frames.removeLast()
                continue
            }
            val covered = minOf(left, hashes.size - start)
            val window = runCatching {
                sessionContext.database.getArrayDataWindow(listRef, offset = start, limit = covered)?.toList().orEmpty()
            }.getOrNull()
            if (window == null) {
                // ⚠⚠ A failed read is not "all dangling". Stepping past would leave old members listed for
                // good: the page is acknowledged, so the tombstone is not served again. The old walk.
                reapWholeFrame(sessionContext, frames, point, ordering)
                continue
            }
            if (window.isEmpty()) {
                // Every member in range is dangling (its row gone), or unreadable: step past them.
                frame.anchor.at(start + covered - 1, hashes[start + covered - 1])
                // ⚠ Charged per position: each is a read that missed, and `covered` never exceeds the budget.
                left -= covered
                continue
            }
            // The window is the range in order, less its dangling members: each member is found at its
            // raw position by hash, walking forward. `reaped` counts the rows this window took out ahead
            // of the current one, which moved it left in the stored list.
            var raw = start
            var reaped = 0
            for (member in window) {
                if (left <= 0) return ReapCursor(frames)
                left--
                val anyId = sessionContext.getDataId(member)
                val hash = anyId?.getDataIdHash()
                val from = raw
                while (hash != null && raw < start + covered && hashes[raw] != hash) raw++
                if (hash == null || raw >= start + covered) {
                    // ⚠ Cannot place it, so cannot step past it. Stopping would leave the rest listed for
                    // good (the page is acknowledged, the tombstone not served again): the old walk.
                    println("WARN FolderMerger: cannot place a member of ${frame.folderId}; walking it whole")
                    reapWholeFrame(sessionContext, frames, point, ordering)
                    break
                }
                // Dangling members stepped past on the way are charged too.
                left -= raw - from
                val position = raw - reaped
                raw++
                val memberId = anyId as? DataId.StringDataId
                if (memberId == null) {
                    // Not a file id: skipped, as [reapUnder] skips it.
                    frame.anchor.at(position, hash)
                    continue
                }
                val version = ordering.versionOf(memberId)
                if (version == null || version.compare(point) > 0) {
                    // Kept (see [reapMembersDeletedAt]); a kept subfolder is walked next, depth first.
                    frame.anchor.at(position, hash)
                    if (version != null && member.isFolder()) {
                        frames.add(ReapFrame(memberId))
                        break
                    }
                    continue
                }
                ordering.recordReap(memberId, point)
                left -= sessionContext.drainDeleteCascadeSlice(memberId, WriteOrigin.SYNC_INGEST, left, deadline)
                // Its subtree may not be drained yet: the next slice examines it again and carries on.
                if (left <= 0) return ReapCursor(frames)
                removeAndDelete(sessionContext, listRef, memberId)
                reaped++
                left--
                if (deadline.hasPassedNow()) return ReapCursor(frames)
            }
        }
        return null
    }

    /** The unbounded [reapUnder] for the innermost folder, which is then done. */
    private fun reapWholeFrame(
        sessionContext: SessionContext,
        frames: ArrayDeque<ReapFrame>,
        point: HybridLogicalClock,
        ordering: SubtreeReapOrdering,
    ) {
        reapUnder(sessionContext, frames.removeLast().folderId, point, ordering)
    }

    /** One folder of a resumable reap, resuming at its [anchor] (see [ListAnchor]). */
    private class ReapFrame(val folderId: DataId.EntityDataId) {
        val anchor = ListAnchor()
    }

    private class ReapCursor(val frames: ArrayDeque<ReapFrame>)

    private fun listRefOf(sessionContext: SessionContext, folderId: DataId.EntityDataId) = ArrayDatabaseReference(
        arrayId = DataId.EntityFieldDataId.create(
            context = sessionContext.context,
            type = TList.ID,
            parentEntity = folderId,
            fieldRef = Folder.Fields.FILES,
        ),
        isEntity = false,
        elementSchemaId = File.ID,
    )

    private fun Data.isFolder(): Boolean = this is Folder || (this is Entity<*> && type.get() == Folder.ID)

    /** A reaped member's removal, after its reap point is recorded: out of the list, bytes, then row. */
    private fun removeAndDelete(sessionContext: SessionContext, listRef: ArrayDatabaseReference, memberId: DataId.StringDataId) {
        // Ingest origin: this replays a peer's delete, and must not broadcast as a new edit.
        sessionContext.database.removeFromArray(reference = listRef, dataId = memberId, origin = WriteOrigin.SYNC_INGEST)
        // Bytes first, as `DeletedFolderSubtreeReaper` does: after the row is gone nothing else knows
        // the path, and this delete is not ingest-origin, so no orphaned-bytes record is made either. A
        // no-op for a folder (its subtree's leaves are the reaper's).
        fileDatabase?.deleteBytesOfRow(memberId.keyValue.get())
        // Default origin, as `DeletedFolderSubtreeReaper` deletes a reaped member.
        sessionContext.deleteData(memberId)
    }

    private fun reapUnder(
        sessionContext: SessionContext,
        folderId: DataId.EntityDataId,
        point: HybridLogicalClock,
        ordering: SubtreeReapOrdering,
    ) {
        val listRef = listRefOf(sessionContext, folderId)
        // Snapshot: the loop below edits the list it walks. A leaf has no list row and ends here.
        val members = runCatching { sessionContext.database.getArrayData(listRef)?.toList() }
            .getOrNull() ?: return
        members.forEach { member ->
            val memberId = sessionContext.getDataId(member) as? DataId.StringDataId ?: return@forEach
            val version = ordering.versionOf(memberId)
            when {
                version == null -> Unit
                version.compare(point) > 0 -> reapUnder(sessionContext, memberId, point, ordering)
                else -> {
                    ordering.recordReap(memberId, point)
                    removeAndDelete(sessionContext, listRef, memberId)
                }
            }
        }
    }

    private fun getPath(data: Data): String {
        return if (data is Entity<*>) {
            data.getFieldValue<TString>(File.Field.PATH).get()
        } else {
            (data as Composite).getField<TString>(File.Field.PATH).get()
        }
    }

    // size + lastModifiedAt are mutable value properties (§3.3), present only on
    // entities. A plain composite child (or unset property) falls back to 0,
    // which keeps the per-path conflict tie-break total — in production, folder
    // children are entities that carry the property.
    private fun getFileSize(data: Data): Long =
        (data as? Entity<*>)?.get(File.Size)?.get() ?: 0L

    private fun getLastModified(data: Data): Long =
        (data as? Entity<*>)?.get(File.LastModifiedAt)?.get() ?: 0L

    // Nullable (not 0-fallback like size/lastModified): absent createdAt must
    // not win the `minOrNull` tie-break against a real timestamp.
    private fun getCreatedAt(data: Data): Long? =
        (data as? Entity<*>)?.get(File.CreatedAt)?.get()
}
