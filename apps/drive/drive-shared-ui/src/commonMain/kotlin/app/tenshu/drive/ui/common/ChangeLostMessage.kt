package app.tenshu.drive.ui.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.tenshu.drive.data.ChangeLostSummary
import app.tenshu.drive.shared.resources.Res
import app.tenshu.drive.shared.resources.change_lost_dismiss
import app.tenshu.drive.shared.resources.change_lost_dismiss_all
import app.tenshu.drive.shared.resources.change_lost_text
import app.tenshu.drive.shared.resources.change_lost_text_many
import app.tenshu.drive.shared.resources.change_lost_text_plus_one
import org.jetbrains.compose.resources.stringResource

/**
 * CR-2 B4 P3 (`content-plane-cr2-b4-spec.md` §2.4): changes to one or more files were lost — another
 * device deleted them while the changes waited, and no device held their bytes. Names the newest,
 * counts the rest, and one tap dismisses every notice it covers; Control's feed keeps the synced rows.
 */
@Composable
fun ChangeLostMessage(summary: ChangeLostSummary, onDismiss: (List<String>) -> Unit, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        shape = MaterialTheme.shapes.medium,
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.Warning,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer,
            )
            Text(
                text = when (summary.others) {
                    0 -> stringResource(Res.string.change_lost_text, summary.newest.fileName)
                    1 -> stringResource(Res.string.change_lost_text_plus_one, summary.newest.fileName)
                    else -> stringResource(Res.string.change_lost_text_many, summary.newest.fileName, summary.others)
                },
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            TextButton(onClick = { onDismiss(summary.ids) }) {
                Text(
                    stringResource(
                        if (summary.others == 0) Res.string.change_lost_dismiss else Res.string.change_lost_dismiss_all,
                    ),
                )
            }
        }
    }
}
