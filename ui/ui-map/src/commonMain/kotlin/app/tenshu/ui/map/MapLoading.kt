package app.tenshu.ui.map

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.tenshu.ui.map.resources.Res
import app.tenshu.ui.map.resources.basemap_loading
import app.tenshu.ui.theme.spacing
import org.jetbrains.compose.resources.stringResource

/**
 * What stands in the map's place while it starts (`photos-places-map.md` §6.1b): a small spinner and
 * "Loading map…" on the no-map surface's colour, filling its parent.
 *
 * Drawn over a map that is being looked up, whose tiles are being resolved, and, on the desktop, over a
 * live map until the engine has drawn its first complete frame: without it that time is an empty square,
 * which reads as broken (found on Windows, 2026-12-24).
 *
 * ⚠ It takes no pointer input, so a user who drags or scrolls while it stands still moves the map under it.
 * ⚠ Only while a map is on its way: where none will draw, [NoBasemapSurface] says "Map not available".
 */
@Composable
fun MapLoading(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .testTag(MAP_LOADING_TAG),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.s),
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                stringResource(Res.string.basemap_loading),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** On [MapLoading], for tests that must tell a map on its way from an empty or unavailable one. */
const val MAP_LOADING_TAG = "mapLoading"
