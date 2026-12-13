package app.tenshu.ui.image

import app.tenshu.windows.WicImageDecoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * On Windows a HEIC/HEIF opens only through WIC, and only with two Store extensions: the *HEIF Image
 * Extension* (the container) and the *HEVC Video Extensions* (the iPhone's payload). WIC's probe
 * ([WicImageDecoder.heifSupport]) decodes a real HEIC to tell which one is missing. Elsewhere — macOS
 * decodes HEIC through ImageIO, Linux has no codec to offer — there is nothing to suggest.
 *
 * ⚠ The probe is blocking on its first call (COM, codec DLLs, one decode), so it runs on
 * [Dispatchers.IO], never on the caller's — a composition's — thread.
 */
actual suspend fun imageCodecAdvice(fileName: String): ImageCodecAdvice {
    if (!isHeifName(fileName)) return ImageCodecAdvice.NONE
    return when (withContext(Dispatchers.IO) { WicImageDecoder.heifSupport() }) {
        WicImageDecoder.HeifSupport.MISSING_HEIF -> ImageCodecAdvice.INSTALL_HEIF_EXTENSIONS
        WicImageDecoder.HeifSupport.MISSING_HEVC -> ImageCodecAdvice.INSTALL_HEVC_EXTENSIONS
        WicImageDecoder.HeifSupport.OK, null -> ImageCodecAdvice.NONE
    }
}

/**
 * Starts WIC's HEIC probe on a background thread, so a synchronous caller later
 * (`isImagePreviewSupported`, which a ViewModel asks while it is built) finds the answer cached instead
 * of paying for COM and the codec DLLs on the UI thread. Off Windows the thread answers at once. Call
 * once at startup.
 */
fun warmImageCodecProbe() {
    Thread({ runCatching { WicImageDecoder.heifSupport() } }, "wic-heif-probe").apply { isDaemon = true }.start()
}
