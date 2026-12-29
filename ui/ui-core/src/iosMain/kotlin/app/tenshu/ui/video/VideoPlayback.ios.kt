package app.tenshu.ui.video

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier

/** The iOS apps play video from SwiftUI (`AVPlayer`), never through this Compose seam. */
actual fun isVideoPlaybackSupported(): Boolean = false

actual fun isStreamingPreviewSupported(): Boolean = false

@Composable
actual fun VideoPlayer(
    source: VideoSource,
    modifier: Modifier,
    onStateChanged: (VideoPlaybackState) -> Unit,
) {
    LaunchedEffect(source) { onStateChanged(VideoPlaybackState.Failed("no Compose player on iOS")) }
}
