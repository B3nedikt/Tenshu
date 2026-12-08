package org.tenshu.photo.client

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.tenshu.core.collection.list.flow
import org.tenshu.core.collection.list.toList
import org.tenshu.core.getOrNull
import org.tenshu.photo.PhotoService
import org.tenshu.photo.PreviewBackfillFigures
import org.tenshu.photo.toFigures

/**
 * How far the preview backfill has got on this device (`suite-sync-status.md` §14.2, SS-4c): the
 * newest writer's row, or `null` when no pass has written one yet — or when the read failed.
 *
 * ⚠ `null` is "nothing to say", and the settings line is then absent rather than "0 of 0": a device
 * whose pass has not run yet has not counted anything, and a zero would be a claim.
 */
fun PhotoService.previewBackfill(): Flow<PreviewBackfillFigures?> =
    previewBackfillStatuses.flow().map { result ->
        result.getOrNull()?.toList()
            ?.map { it.toFigures() }
            ?.let(PreviewBackfillFigures::newest)
    }
