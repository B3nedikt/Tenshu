package org.tenshu.photo.proxy

import org.tenshu.core.collection.list.TList
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.entity.DataId
import org.tenshu.photo.PhotoService
import org.tenshu.photo.PreviewBackfillFigures
import org.tenshu.photo.PreviewBackfillStatus

/**
 * The writer key when the host declared no app id (test wirings, mostly). A reader takes the newest
 * row whatever its key, so this one is read like any other.
 */
const val PREVIEW_BACKFILL_UNNAMED_WRITER = "unnamed"

/**
 * Replace [writerId]'s [PreviewBackfillStatus] row with [figures] (`suite-sync-status.md` §14.2,
 * SS-4c). Proxy-side, local, never emitted: the relation is not maintained and the type is not
 * `Syncable`, so nothing here reaches a block or the relay (SS-D6).
 *
 * ⚠ Remove-then-add under one transaction, the way `SyncCatchUp` writes its row: the relation is
 * one array of member hashes, and an upsert that only saved the row would leave a reader of the
 * array looking at the old member.
 */
fun SessionContext.writePreviewBackfillStatus(writerId: String?, figures: PreviewBackfillFigures) {
    val key = writerId?.takeIf { it.isNotBlank() } ?: PREVIEW_BACKFILL_UNNAMED_WRITER
    val ref = ArrayDatabaseReference(
        arrayId = DataId.RelationDataId.create(
            context = context,
            type = TList.ID,
            relationId = PhotoService.Relations.PREVIEW_BACKFILL,
        ),
        isEntity = false,
        elementSchemaId = PreviewBackfillStatus.ID,
    )
    val rowId = DataId.StringDataId.create(context = context, type = PreviewBackfillStatus.ID, keyValue = key)
    val row = PreviewBackfillStatus.create(
        context = context,
        writerId = key,
        state = figures.state,
        total = figures.total,
        present = figures.present,
        unavailable = figures.unavailable,
        updatedAtMillis = figures.updatedAtMillis,
    )
    database.transaction {
        database.removeFromArray(ref, rowId)
        database.addToArray(ref, row)
    }
}
