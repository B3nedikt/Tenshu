package app.tenshu.photos.ui.screens.places

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import app.tenshu.photos.model.Photo
import app.tenshu.photos.ui.components.PreviewLoader

/** Android never draws Apple Maps (AP-D2): no switch is bound there, so nothing calls this. */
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
    Box(modifier)
}
