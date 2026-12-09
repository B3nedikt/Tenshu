package app.tenshu.ui.map

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import app.tenshu.basemap.boundsOf
import app.tenshu.macos.MacLiveMapView
import app.tenshu.macos.MacMapSnapshotter

/**
 * Desktop `actual`: a geographic route line in MapLibre over local tiles, or the route's true shape
 * ([RoutePolyline]) on [NoBasemapSurface] where no engine or no map data is available. Tiles come from
 * [streamSource], then a downloaded region, then the bundled demo.
 *
 * ⚠⚠ **Unless Apple Maps is elected** (AM-5, D6): off by default, macOS-only. An inline hero is then an
 * `MKMapSnapshotter` image with the line drawn *inside* it, because the snapshot owns the projection and
 * re-drawing over the image would disagree at the edges. A full-screen route (`height == null`) is a live
 * `MKMapView` ([AppleLiveRouteMap]).
 */
@Composable
actual fun RouteBasemap(
    route: List<BasemapCoord>,
    modifier: Modifier,
    height: Dp?,
    regionBundlePath: String?,
    streamSource: RegionStreamSource?,
    interactive: Boolean,
    content: @Composable BoxScope.() -> Unit,
) {
    if (route.size < 2) {
        NoBasemapSurface(modifier = modifier, height = height, content = content)
        return
    }
    val elected = DesktopMapRendererControl.usesAppleMaps
    when (
        desktopRouteEngine(
            elected = elected,
            // ⚠ Asked only of an elected user: neither check loads native code, but neither has any
            // business running for someone who never chose Apple.
            snapshotAvailable = elected && MacMapSnapshotter.isAvailable(),
            liveViewAvailable = elected && MacLiveMapView.isAvailable(),
            height = height,
        )
    ) {
        DesktopRouteEngine.AppleLiveView -> {
            AppleLiveRouteMap(route = route, modifier = modifier, content = content)
            return
        }
        DesktopRouteEngine.AppleSnapshot -> {
            AppleMapsSnapshot(
                modifier = modifier,
                height = height,
                center = route.first(),
                route = route,
                colorHex = MaterialTheme.colorScheme.primary.toBasemapHex(),
                content = content,
            )
            return
        }
        DesktopRouteEngine.Default -> Unit
    }
    LiveOrNoBasemap(
        scene = DesktopBasemapScene.Route(route, interactive),
        target = boundsOf(route),
        regionBundlePath = regionBundlePath,
        streamSource = streamSource,
        modifier = modifier,
        height = height,
        // The line goes first so the chip and any tap overlay in [content] stay above it.
        noMapOverlay = { RoutePolyline(route) },
        content = content,
    )
}

/** This colour as the opaque `#RRGGBB` the helper strokes the route with (D8). */
private fun Color.toBasemapHex(): String {
    fun channel(value: Float) = ((value.coerceIn(0f, 1f) * 255).toInt()).toString(16).padStart(2, '0')
    return "#${channel(red)}${channel(green)}${channel(blue)}"
}
