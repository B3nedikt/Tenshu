package org.tenshu.sync.proxy

import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.entity.DataId
import org.tenshu.sync.common.PendingBlockRevive
import org.tenshu.sync.common.RemovedContents
import org.tenshu.sync.common.RevivedContent
import org.tenshu.sync.common.contentIdSet
import org.tenshu.sync.common.reviveList

/**
 * A refused block's revive, by `blockId` ([PendingBlockRevive]; CR-2 B4 §2.2).
 *
 * ⚠ Stateless over the local store, like [PendingBlockEdgeStore], and written through the `Database`
 * API only, so no observer sees it and nothing about it is synced.
 */
class PendingBlockReviveStore(private val sessionContext: SessionContext) {

    fun save(blockId: String, revive: List<RevivedContent>) {
        if (revive.isEmpty()) return
        sessionContext.database.saveData(PendingBlockRevive.create(sessionContext.context, blockId, revive))
    }

    /** The revive recorded against [blockId], or empty. */
    fun reviveOf(blockId: String): List<RevivedContent> =
        (sessionContext.database.getData(rowId(blockId)) as? PendingBlockRevive)?.reviveList().orEmpty()

    fun delete(blockId: String) {
        sessionContext.database.deleteData(rowId(blockId))
    }

    private fun rowId(blockId: String): DataId = DataId.StringDataId.create(
        context = sessionContext.context,
        type = PendingBlockRevive.ID,
        keyValue = blockId,
    )
}

/**
 * The content each removed holder named, by wire name ([RemovedContents]; CR-2 B4 §2.3).
 *
 * ⚠ Stateless over the local store; written through the `Database` API only.
 */
class RemovedContentsStore(private val sessionContext: SessionContext) {

    /** Adds [contentIds] to [holder]'s entry (a holder removed twice keeps both sets until consumed). */
    fun record(holder: String, contentIds: Set<String>) {
        if (contentIds.isEmpty()) return
        val merged = contentsOf(holder) + contentIds
        sessionContext.database.saveData(RemovedContents.create(sessionContext.context, holder, merged))
    }

    fun contentsOf(holder: String): Set<String> =
        (sessionContext.database.getData(rowId(holder)) as? RemovedContents)?.contentIdSet().orEmpty()

    /** Drops [holder]'s entry once the removal naming it was accepted. Absent rows are ignored. */
    fun consume(holder: String) {
        sessionContext.database.deleteData(rowId(holder))
    }

    private fun rowId(holder: String): DataId = DataId.StringDataId.create(
        context = sessionContext.context,
        type = RemovedContents.ID,
        keyValue = holder,
    )
}
