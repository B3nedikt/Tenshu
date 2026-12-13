package app.tenshu.drive.ui.common

import app.tenshu.macos.MacImageDecoder
import app.tenshu.ui.image.isHeifName
import app.tenshu.windows.WicImageDecoder

/**
 * Skia covers the everyday raster formats; HEIC/HEIF need the platform's own codec — the
 * [MacImageDecoder] bridge on macOS, WIC with the Store's HEIF and HEVC extensions on Windows
 * ([WicImageDecoder.heifSupport], which decodes a real HEIC to find out). Where neither is there
 * (Linux, a Windows PC missing either extension) those files route to the open-in-another-app
 * fallback rather than to a viewer that would fail, and on Windows that surface says which extension
 * to install.
 *
 * ⚠ The WIC probe blocks on its first call, so the preview ViewModel asks this on its IO context, never
 * on the UI thread; Drive's desktop `main` also starts the probe in the background at launch
 * (`warmImageCodecProbe`), so the first HEIC usually finds the answer cached.
 */
actual fun isImagePreviewSupported(fileName: String): Boolean =
    !isHeifName(fileName) || MacImageDecoder.isAvailable() ||
        WicImageDecoder.heifSupport() == WicImageDecoder.HeifSupport.OK
