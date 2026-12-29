package app.tenshu.drive.ui.common

import app.tenshu.macos.MacImageDecoder
import app.tenshu.ui.image.isCameraRawName
import app.tenshu.ui.image.isHeifName
import app.tenshu.windows.WicImageDecoder

/**
 * Skia covers the everyday raster formats; HEIC/HEIF and camera raw need the platform's own codec — the
 * [MacImageDecoder] bridge on macOS; on Windows WIC, with the Store's HEIF and HEVC extensions for a HEIC
 * ([WicImageDecoder.heifSupport]) and its *Raw Image Extension* for a raw ([WicImageDecoder.rawSupport]),
 * each found by decoding a real file. Where neither is there (Linux, a Windows PC missing an extension)
 * those files route to the open-in-another-app fallback rather than to a viewer that would fail, and on
 * Windows that surface says which extension to install.
 *
 * ⚠ The WIC probes block on their first call, so the preview ViewModel asks this on its IO context, never
 * on the UI thread; Drive's desktop `main` also starts them in the background at launch
 * (`warmImageCodecProbe`), so the first HEIC or raw usually finds the answer cached.
 */
actual fun isImagePreviewSupported(fileName: String): Boolean = when {
    isHeifName(fileName) -> MacImageDecoder.isAvailable() ||
        WicImageDecoder.heifSupport() == WicImageDecoder.HeifSupport.OK

    isCameraRawName(fileName) -> MacImageDecoder.isAvailable() ||
        WicImageDecoder.rawSupport() == WicImageDecoder.RawSupport.OK

    else -> true
}
