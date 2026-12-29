package app.tenshu.control.ui.screens.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Update
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tenshu.control.shared.resources.Res
import app.tenshu.control.shared.resources.home_schema_hold_body
import app.tenshu.control.shared.resources.home_schema_hold_title
import app.tenshu.control.ui.screens.home.SchemaHoldRowViewModel
import org.jetbrains.compose.resources.stringResource

/**
 * The passive "some data is waiting for a Control update" row on Control's home
 * (`core-schema-fence-relaxation.md` §4.6). State lives in [SchemaHoldRowViewModel].
 *
 * ⚠ Not an error and not the fence banner's colours: everything on the device is safe and
 * everything else is syncing. No button and no dismiss, as for the fence banner: it stays
 * until the update. It names no app, because nothing maps a service to the app that shows it.
 */
@Composable
fun SchemaHoldRow(
    viewModel: SchemaHoldRowViewModel,
    modifier: Modifier = Modifier,
) {
    val visible by viewModel.visible.collectAsStateWithLifecycle()
    AnimatedVisibility(visible = visible, modifier = modifier) {
        SchemaHoldRowContent()
    }
}

@Composable
internal fun SchemaHoldRowContent(modifier: Modifier = Modifier) {
    Card(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(imageVector = Icons.Default.Update, contentDescription = null)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = stringResource(Res.string.home_schema_hold_title),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = stringResource(Res.string.home_schema_hold_body),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}
