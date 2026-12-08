package org.tenshu.file.proxy

import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.file.ThumbnailPreferences
import org.tenshu.preference.StringListAdapter

/**
 * The preview backfill's completion marker (`suite-sync-status.md` §14.2, SS-4b), one per device,
 * through the device-setting seam the thumbnail backfill's marker uses.
 *
 * ⚠ Written when a run settles over a non-empty library — every still has its `LARGE` here, is
 * recorded unavailable, or is deferred after a failed fetch — and never read by the pass itself (it walks every tick). Its one reader is the index pass's pull gate
 * (SS-D12): the `LARGE` pass runs before indexing pulls its `XLARGE` rungs.
 */
fun SessionContext.readLargePreviewBackfillMarker(deviceId: String): String? =
    StringListAdapter.fromData(readDeviceSettingData(deviceId, MARKER_ID))?.singleOrNull()

/** Whether this device's preview backfill has accounted for every still once, at the current format. */
fun SessionContext.largePreviewBackfillDone(deviceId: String): Boolean =
    readLargePreviewBackfillMarker(deviceId) == LargePreviewBackfill.MARKER

suspend fun SessionContext.writeLargePreviewBackfillMarker(deviceId: String, marker: String) =
    writeDeviceSettingValue(
        deviceId = deviceId,
        preferenceId = MARKER_ID,
        value = StringListAdapter.toData(listOf(marker), context),
    )

private val MARKER_ID: String = ThumbnailPreferences.LargePreviewBackfillMarker.id
