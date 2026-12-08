package app.tenshu.photos.ui.screens.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import app.tenshu.photos.settings.PreviewBackfillLine
import app.tenshu.photos.shared.resources.*
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/**
 * *"Previews on this device — 1,240 of 5,000 · Waiting for Wi-Fi"* (`suite-sync-status.md` §14.2,
 * SS-4c): how far the preview backfill has got, in Settings, where a user goes to ask — **never** on
 * the grid (§14.6). The decision is [PreviewBackfillLine]'s; this only words it.
 */
@Composable
internal fun PreviewBackfillRow(line: PreviewBackfillLine, modifier: Modifier = Modifier) {
    ListItem(
        headlineContent = { Text(stringResource(Res.string.photos_preview_backfill_title)) },
        supportingContent = {
            Text(previewBackfillText(line), modifier = Modifier.testTag(SETTINGS_PREVIEW_BACKFILL_TAG))
        },
        modifier = modifier.fillMaxWidth(),
    )
}

/** The supporting line: the count, then why it is not moving, then the stills with no preview. */
@Composable
internal fun previewBackfillText(line: PreviewBackfillLine): String {
    val separator = stringResource(Res.string.photos_preview_backfill_group_separator)
    val parts = buildList {
        if (line.counted) {
            val total = PreviewBackfillLine.grouped(line.total, separator)
            add(
                if (line.complete) stringResource(Res.string.photos_preview_backfill_all, total)
                else stringResource(
                    Res.string.photos_preview_backfill_progress,
                    PreviewBackfillLine.grouped(line.done, separator),
                    total,
                ),
            )
        }
        line.reason?.let { add(reasonText(it)) }
        if (line.unavailable > 0) {
            val count = line.unavailable.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            add(
                pluralStringResource(
                    Res.plurals.photos_preview_backfill_unavailable,
                    count,
                    PreviewBackfillLine.grouped(line.unavailable, separator),
                ),
            )
        }
    }
    return parts.joinToString(" · ")
}

@Composable
private fun reasonText(reason: PreviewBackfillLine.Reason): String = stringResource(
    when (reason) {
        PreviewBackfillLine.Reason.DOWNLOADING -> Res.string.photos_preview_backfill_downloading
        PreviewBackfillLine.Reason.WAITING_WIFI -> Res.string.photos_preview_backfill_waiting_wifi
        PreviewBackfillLine.Reason.WAITING_CATCH_UP -> Res.string.photos_preview_backfill_waiting_catch_up
        PreviewBackfillLine.Reason.LOW_SPACE -> Res.string.photos_preview_backfill_low_space
        PreviewBackfillLine.Reason.WAITING_CONNECTION -> Res.string.photos_preview_backfill_waiting_connection
        PreviewBackfillLine.Reason.PAUSED -> Res.string.photos_preview_backfill_paused
    },
)

/** Test handle for the preview backfill's supporting line. */
const val SETTINGS_PREVIEW_BACKFILL_TAG = "settingsPreviewBackfill"
