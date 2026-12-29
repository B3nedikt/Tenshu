package app.tenshu.drive.ui.common

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.tenshu.drive.export.DeviceExportController
import app.tenshu.drive.export.ExportOutcome
import app.tenshu.drive.export.ExportProgress
import app.tenshu.drive.shared.resources.Res
import app.tenshu.drive.shared.resources.device_export_cancel
import app.tenshu.drive.shared.resources.device_export_done
import app.tenshu.drive.shared.resources.device_export_empty
import app.tenshu.drive.shared.resources.device_export_failed
import app.tenshu.drive.shared.resources.device_export_partial
import app.tenshu.drive.shared.resources.device_export_preparing
import app.tenshu.drive.shared.resources.device_export_progress
import org.jetbrains.compose.resources.getString
import org.koin.core.context.GlobalContext
import org.jetbrains.compose.resources.stringResource

/**
 * The app's export controller where *Save to device* can do something here, else `null`
 * (`drive-save-to-device.md`). ⚠ The shells draw their entry only for a non-null answer: a missing
 * row is the honest form of a missing feature.
 */
fun deviceExportControllerOrNull(): DeviceExportController? =
    GlobalContext.getOrNull()?.getOrNull<DeviceExportController>()?.takeIf { it.available }

const val DEVICE_EXPORT_PROGRESS_TAG = "deviceExportProgress"

/** The running export: how far it is, and the one way to stop it. */
@Composable
fun DeviceExportProgressCard(progress: ExportProgress, onCancel: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.fillMaxWidth().padding(16.dp).testTag(DEVICE_EXPORT_PROGRESS_TAG),
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 6.dp,
        shadowElevation = 6.dp,
    ) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    modifier = Modifier.weight(1f),
                    // ⚠ The total is unknown while a folder is still being listed.
                    text = if (progress.total == 0) stringResource(Res.string.device_export_preparing)
                    else stringResource(
                        Res.string.device_export_progress,
                        minOf(progress.done + 1, progress.total),
                        progress.total,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
                TextButton(onClick = onCancel) { Text(stringResource(Res.string.device_export_cancel)) }
            }
            if (progress.total == 0) {
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(end = 8.dp))
            } else {
                LinearProgressIndicator(
                    progress = { progress.done.toFloat() / progress.total },
                    modifier = Modifier.fillMaxWidth().padding(end = 8.dp),
                )
            }
        }
    }
}

/** What an ended export says. Both numbers when some failed, so a partial save never reads as done. */
suspend fun deviceExportMessage(outcome: ExportOutcome): String = when {
    outcome.nothingToSave -> getString(Res.string.device_export_empty)
    outcome.saved == 0 -> getString(Res.string.device_export_failed)
    outcome.failed == 0 -> getString(Res.string.device_export_done, outcome.saved)
    else -> getString(Res.string.device_export_partial, outcome.saved, outcome.failed)
}
