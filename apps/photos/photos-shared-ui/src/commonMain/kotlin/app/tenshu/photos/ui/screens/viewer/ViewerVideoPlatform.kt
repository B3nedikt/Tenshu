package app.tenshu.photos.ui.screens.viewer

import app.tenshu.ui.video.isStreamingPreviewSupported
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import app.tenshu.ui.video.isVideoPlaybackSupported

/**
 * Where this platform keeps a video for a player that needs a real file, or `null` where the player
 * reads the stream itself and nothing is written.
 */
expect fun platformViewerVideoFiles(): ViewerVideoFiles?

/** What the viewer can play here, from the shared player seam (`photos-video-support.md` §18). */
fun platformViewerVideoSupport(): ViewerVideoSupport = ViewerVideoSupport(
    plays = ::isVideoPlaybackSupported,
    streams = isStreamingPreviewSupported(),
    files = platformViewerVideoFiles(),
    ioContext = Dispatchers.IO,
)
