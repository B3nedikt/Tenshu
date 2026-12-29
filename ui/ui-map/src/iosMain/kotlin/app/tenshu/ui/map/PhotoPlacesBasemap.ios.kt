package app.tenshu.ui.map

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.Dp

/**
 * iOS `actual`: ⚠ the honest no-map surface ("Map not available"), always.
 *
 * The photo places map is desktop first, then Android (`photos-places-map.md` PM-D4), and no Compose
 * UI ships on iOS (`ui-map-agent.md`). Drawing MapLibre here would be a renderer nobody has watched
 * draw; the schematic would invent streets under the user's photo locations. Neither is honest, so
 * the surface says there is no map and draws [content] (the caller's chrome) on it.
 *
 * ⚠⚠ Never MapKit: the photo map is MapLibre only (`ios-apple-maps-option.md` D6).
 */
@Composable
actual fun PhotoPlacesBasemap(
    points: List<BasemapCoord>,
    current: BasemapCoord?,
    currentThumbnail: ImageBitmap?,
    modifier: Modifier,
    height: Dp?,
    initialCamera: BasemapCoord?,
    regionBundlePath: String?,
    installedRegion: RegionStreamSource?,
    opening: Int,
    onVisibleArea: (PhotoMapArea) -> Unit,
    streamAfterGesture: PhotoMapStreamProvider?,
    onStreaming: (Boolean) -> Unit,
    openOnline: Boolean,
    openOnlineAt: BasemapCoord?,
    onUserTouch: () -> Unit,
    content: @Composable BoxScope.() -> Unit,
) {
    NoBasemapSurface(modifier = modifier, height = height, content = content)
}
