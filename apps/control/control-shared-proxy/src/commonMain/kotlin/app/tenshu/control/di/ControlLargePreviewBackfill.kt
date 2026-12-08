package app.tenshu.control.di

import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.entity.DataId
import org.tenshu.file.proxy.LargePreviewBackfill
import org.tenshu.file.proxy.LargePreviewBackfillSeams
import org.tenshu.photo.PreviewBackfillFigures
import org.tenshu.photo.PreviewBackfillStatus
import org.tenshu.photo.toFigures
import org.tenshu.photo.proxy.PREVIEW_BACKFILL_UNNAMED_WRITER
import org.tenshu.photo.proxy.writePreviewBackfillStatus
import org.tenshu.sync.SyncCatchUpStatus

/**
 * The preview backfill's seams as a runtime wires them (`suite-sync-status.md` §14.2, SS-4b/SS-4c):
 * the pass lives in `:file-service-proxy`, its catch-up in the sync service and its status row in the
 * photo service — and composition across services is the host's job (`MediaLibrarySeams`' rule).
 * One function in common code, so every runtime that wires the pass builds **the same** seams and a
 * test builds them too. ⚠ Today that is Android and desktop only — iOS is owed (§15.5).
 *
 * @param hostAppId the runtime's own app id: the key its catch-up row is written under, and the key
 *   its status row is written under (one row per writer, §13's lesson).
 */
fun controlLargePreviewBackfill(hostAppId: String?): LargePreviewBackfillSeams {
    val writer = hostAppId?.takeIf { it.isNotBlank() }
    return LargePreviewBackfillSeams(
        catchingUp = { sessionContext -> sessionContext.runtimeCatchingUp(writer) },
        publish = { sessionContext, state, counts, nowMillis ->
            sessionContext.publishPreviewBackfill(writer, state, counts, nowMillis)
        },
    )
}

/**
 * Whether this runtime's own [SyncCatchUpStatus] row reads `catchingUp` — the row `SyncCatchUp`
 * writes before a page of rows is applied and settles at tick end.
 *
 * ⚠ The stored row, not the in-memory flag: the op factory is built before the sync components
 * exist, and the row is what every reader of this runtime's pull already trusts. ⚠ The writer's own
 * row only, as `SyncService.catchUp` reads it: a sibling's `true` left by a killed process would hold
 * the pass back for ever.
 */
internal fun SessionContext.runtimeCatchingUp(writerId: String?): Boolean {
    val key = writerId ?: SyncCatchUpStatus.UNNAMED_WRITER
    val rowId = DataId.StringDataId.create(context = context, type = SyncCatchUpStatus.ID, keyValue = key)
    val stored = database.getData(rowId, asEntity = false, projection = null) as? SyncCatchUpStatus
    return stored?.catchingUp?.get() == true
}

/**
 * Writes the status row. A waiting run publishes no counts — it did not walk — so the last row's
 * counts are kept and only the reason changes; with no row yet, the counts are zero, which the
 * settings line reads as "nothing counted yet" rather than as "0 of 0".
 */
internal fun SessionContext.publishPreviewBackfill(
    writerId: String?,
    state: LargePreviewBackfill.State,
    counts: LargePreviewBackfill.Counts?,
    nowMillis: Long,
) {
    val previous = if (counts == null) storedPreviewBackfill(writerId) else null
    writePreviewBackfillStatus(
        writerId = writerId,
        figures = PreviewBackfillFigures(
            state = state.toStatusState(),
            total = counts?.total ?: previous?.total ?: 0L,
            present = counts?.present ?: previous?.present ?: 0L,
            unavailable = counts?.unavailable ?: previous?.unavailable ?: 0L,
            updatedAtMillis = nowMillis,
        ),
    )
}

private fun SessionContext.storedPreviewBackfill(writerId: String?): PreviewBackfillFigures? {
    val key = writerId ?: PREVIEW_BACKFILL_UNNAMED_WRITER
    val rowId = DataId.StringDataId.create(context = context, type = PreviewBackfillStatus.ID, keyValue = key)
    return (database.getData(rowId, asEntity = false, projection = null) as? PreviewBackfillStatus)?.toFigures()
}

/** The pass's vocabulary onto the row's. ⚠ Exhaustive, so a new pass state cannot ship unmapped. */
internal fun LargePreviewBackfill.State.toStatusState(): String = when (this) {
    LargePreviewBackfill.State.DOWNLOADING -> PreviewBackfillStatus.STATE_DOWNLOADING
    LargePreviewBackfill.State.WAITING_WIFI -> PreviewBackfillStatus.STATE_WAITING_WIFI
    LargePreviewBackfill.State.WAITING_CATCH_UP -> PreviewBackfillStatus.STATE_WAITING_CATCH_UP
    LargePreviewBackfill.State.LOW_SPACE -> PreviewBackfillStatus.STATE_LOW_SPACE
    LargePreviewBackfill.State.WAITING_CONNECTION -> PreviewBackfillStatus.STATE_WAITING_CONNECTION
    LargePreviewBackfill.State.DONE -> PreviewBackfillStatus.STATE_DONE
}
