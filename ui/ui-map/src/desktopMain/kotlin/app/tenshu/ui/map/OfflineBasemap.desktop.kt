package app.tenshu.ui.map

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.Dp
import app.tenshu.basemap.boundsOf
import app.tenshu.macos.MacMapSnapshotter
import app.tenshu.ui.theme.spacing

/**
 * Desktop `actual`: MapLibre over local tiles through [LiveOrNoBasemap], and [NoBasemapSurface] where
 * no engine or no map data is available. Tiles come from [streamSource], then a downloaded region,
 * then the bundled demo.
 *
 * ⚠⚠ A user who has *elected* Apple Maps in this app gets an `MKMapSnapshotter` hero instead
 * (`ios-apple-maps-option.md` §6.5). That path is off by default, macOS-only, inline heroes only, and
 * gated on BOTH the election and the helper being present (D1, D6).
 */
@Composable
actual fun OfflineBasemap(
    modifier: Modifier,
    height: Dp?,
    seed: Int,
    center: BasemapCoord?,
    regionBundlePath: String?,
    streamSource: RegionStreamSource?,
    content: @Composable BoxScope.() -> Unit,
) {
    // ⚠ `height != null`: a point has an inline Apple path only. The live view serves routes (D6, §8.6).
    if (center != null && appleMapsAllowed(DesktopMapRendererControl.usesAppleMaps, MacMapSnapshotter.isAvailable(), height)) {
        AppleMapsSnapshot(
            modifier = modifier,
            height = height,
            center = center,
            route = emptyList(),
            colorHex = ROUTE_COLOR_FALLBACK,
            content = content,
        )
        return
    }
    if (center == null) {
        NoBasemapSurface(modifier = modifier, height = height, content = content)
        return
    }
    LiveOrNoBasemap(
        scene = DesktopBasemapScene.Point(center),
        target = boundsOf(listOf(center)),
        regionBundlePath = regionBundlePath,
        streamSource = streamSource,
        modifier = modifier,
        height = height,
        noMapOverlay = {},
        content = content,
    )
}

/**
 * The honest desktop surface: a flat background, no invented streets or water, with the chrome
 * reading "Map not available". [data] is [BasemapData.Pending] while an elected map is on its way.
 */
@Composable
internal fun NoBasemapSurface(
    modifier: Modifier,
    height: Dp?,
    data: BasemapData = BasemapData.NotAvailable,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        modifier = modifier
            .basemapSurfaceSize(height)
            .clip(RoundedCornerShape(MaterialTheme.spacing.m))
            .background(MaterialTheme.colorScheme.surfaceContainerLow),
        contentAlignment = Alignment.Center,
    ) {
        CompositionLocalProvider(LocalBasemapData provides data) { content() }
    }
}

/**
 * ⚠ A point hero draws no route line, so this colour is never stroked — the helper takes it
 * unconditionally and ignores it when the route is empty. Named rather than inlined so the next
 * reader does not go looking for where a point map gets a line colour.
 */
internal const val ROUTE_COLOR_FALLBACK = "#2F6FEB"
