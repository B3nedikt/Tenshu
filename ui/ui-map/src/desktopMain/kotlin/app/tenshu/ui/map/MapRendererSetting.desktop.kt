package app.tenshu.ui.map

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import app.tenshu.macos.MacMapSnapshotter
import app.tenshu.ui.map.resources.Res
import app.tenshu.ui.map.resources.basemap_apple_setting_body
import app.tenshu.ui.map.resources.basemap_apple_setting_title
import app.tenshu.ui.theme.spacing
import org.jetbrains.compose.resources.stringResource

/**
 * Desktop `actual`: the Apple Maps election, or nothing at all where there is no Apple to elect.
 *
 * ⚠⚠ Gated on [MacMapSnapshotter.isAvailable], not on the OS name. On Windows and Linux, and on a
 * Mac whose build never produced the helper, there is no second renderer — so the row does not
 * render. An affordance that cannot do what it says would be fabricated; "the helper is here" is
 * the only honest gate.
 *
 * The copy is the same discipline as iOS's `MapRendererSection` and `place-geocoding.md` D5: say
 * what the other party learns **before** the switch, say it is off by default, and name the true
 * scope — **in this app** (D9), because `Preferences` is per-application exactly as
 * `UserDefaults.standard` is per iOS app. ⚠ Unlike iOS, desktop has no map of our own to fall back
 * to, so the copy must not promise one: the alternative to electing is no map.
 */
@Composable
actual fun MapRendererSetting() {
    if (!MacMapSnapshotter.isAvailable()) return
    MapRendererRow(
        checked = DesktopMapRendererControl.usesAppleMaps,
        onCheckedChange = DesktopMapRendererControl::select,
    )
}

/** The election's row, apart from its gate and store so its consent copy can be tested. */
@Composable
internal fun MapRendererRow(checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    val label = stringResource(Res.string.basemap_apple_setting_title)
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = MaterialTheme.spacing.s)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f),
            )
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange,
                modifier = Modifier.semantics { contentDescription = label },
            )
        }
        Text(
            text = stringResource(Res.string.basemap_apple_setting_body),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = MaterialTheme.spacing.xs),
        )
    }
}
