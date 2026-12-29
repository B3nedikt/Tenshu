package app.tenshu.ui.image

import app.tenshu.windows.WicImageDecoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * On Windows a HEIC/HEIF opens only through WIC, and only with two Store extensions: the *HEIF Image
 * Extension* (the container) and the *HEVC Video Extensions* (the iPhone's payload). WIC's probe
 * ([WicImageDecoder.heifSupport]) decodes a real HEIC to tell which one is missing. A camera raw opens only
 * with the *Raw Image Extension*, and its probe ([WicImageDecoder.rawSupport]) decodes a DNG written on the
 * spot. Elsewhere — macOS decodes both through ImageIO, Linux has no codec to offer — there is nothing to
 * suggest.
 *
 * ⚠ The probes are blocking on their first call (COM, codec DLLs, one decode), so they run on
 * [Dispatchers.IO], never on the caller's — a composition's — thread.
 */
actual suspend fun imageCodecAdvice(fileName: String): ImageCodecAdvice = when {
    isHeifName(fileName) -> when (withContext(Dispatchers.IO) { WicImageDecoder.heifSupport() }) {
        WicImageDecoder.HeifSupport.MISSING_HEIF -> ImageCodecAdvice.INSTALL_HEIF_EXTENSIONS
        WicImageDecoder.HeifSupport.MISSING_HEVC -> ImageCodecAdvice.INSTALL_HEVC_EXTENSIONS
        WicImageDecoder.HeifSupport.OK, null -> ImageCodecAdvice.NONE
    }

    isCameraRawName(fileName) -> when (withContext(Dispatchers.IO) { WicImageDecoder.rawSupport() }) {
        WicImageDecoder.RawSupport.MISSING_RAW_EXTENSION -> ImageCodecAdvice.INSTALL_RAW_EXTENSION
        WicImageDecoder.RawSupport.OK, null -> ImageCodecAdvice.NONE
    }

    else -> ImageCodecAdvice.NONE
}

/**
 * Starts WIC's HEIC and camera-raw probes on a background thread, so a synchronous caller later
 * (`isImagePreviewSupported`) finds the answers cached instead of paying for COM and the codec DLLs on the
 * thread that asks. Off Windows the thread answers at once. Call once at startup.
 */
fun warmImageCodecProbe() {
    Thread(
        {
            runCatching { WicImageDecoder.heifSupport() }
            runCatching { WicImageDecoder.rawSupport() }
        },
        "wic-codec-probe",
    ).apply { isDaemon = true }.start()
}
