package app.tenshu.photos.ui.screens.viewer

/**
 * Android's player reads the open stream (API 26+), so no video is ever written to a file.
 * ⚠ Below API 26 there is no stream and, with no file either, the viewer offers no play button.
 */
actual fun platformViewerVideoFiles(): ViewerVideoFiles? = null
