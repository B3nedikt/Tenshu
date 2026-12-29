package app.tenshu.photos.ui.screens.places

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import app.tenshu.photos.model.Photo
import app.tenshu.photos.ui.components.PreviewLoader
import app.tenshu.ui.map.ApplePlacesMap
import app.tenshu.ui.map.ApplePlacesPoints

/** macOS: Apple Maps over the library ([ApplePlacesMap]); the photos are named by their place in [photos]. */
@Composable
internal actual fun PlacesAppleMap(
    enabled: Boolean,
    photos: List<Photo>,
    current: Photo?,
    opening: Int,
    onVisibleArea: (PlacesMapArea) -> Unit,
    onOpen: (Photo) -> Unit,
    loadPreview: PreviewLoader,
    modifier: Modifier,
) {
    val points = remember(photos) { applePlacesPoints(photos) }
    val index = remember(photos, current?.path) { current?.let { c -> photos.indexOfFirst { it.path == c.path } } ?: -1 }
    val latest by rememberUpdatedState(photos)
    ApplePlacesMap(
        enabled = enabled,
        points = points,
        current = index,
        opening = opening,
        onVisibleArea = { onVisibleArea(PlacesMapArea.ofDegrees(it.south, it.west, it.north, it.east)) },
        onOpen = { i -> latest.getOrNull(i)?.let(onOpen) },
        // ⚠ By the list the pins were made from: the controller drops a thumbnail asked under older points.
        loadThumbnail = { i -> photos.getOrNull(i)?.let { loadPreview(it.previewPath, PIN_REQUEST_PX) } },
        modifier = modifier,
    )
}

/** One pin per photo, in order. ⚠ [PlacesMapUiState.mapPhotos] holds located photos only. */
internal fun applePlacesPoints(photos: List<Photo>): ApplePlacesPoints = ApplePlacesPoints(
    latitudes = DoubleArray(photos.size) { (photos[it].latE7 ?: 0L) / E7 },
    longitudes = DoubleArray(photos.size) { (photos[it].lngE7 ?: 0L) / E7 },
    times = LongArray(photos.size) { photos[it].capturedAtMs },
)

private const val E7 = 10_000_000.0

/** A pin is 60 points at most, drawn at 2x on a Retina screen. */
private const val PIN_REQUEST_PX = 128
