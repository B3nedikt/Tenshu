package app.tenshu.ui.video

import app.tenshu.macos.video.MacVideoPlayer

/**
 * macOS streams: AVFoundation asks for byte ranges and the player answers each from the open stream
 * (`MacVideoPlayer.openStream`, `drive-streaming-preview.md` S9), so no decrypted copy is written.
 * Windows' player still takes a local file, and Linux has no player.
 *
 * ⚠ Asks the Mac player alone: a screen reads this for every file it previews, and
 * `desktopVideoBackend()` would also probe Media Foundation on Windows for a picture or a PDF.
 */
actual fun isStreamingPreviewSupported(): Boolean = runCatching { MacVideoPlayer.isAvailable }.getOrDefault(false)
