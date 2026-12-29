package app.tenshu.drive.ui.common

import android.os.Build
import org.tenshu.core.file.isCameraRawName

/**
 * `BitmapFactory` *is* the platform decoder, so Android renders whatever the OS
 * renders — including HEIC, but only from **API 28** (Android 9), where platform
 * HEIF support landed. Below that the module's `minSdk` 24 still applies and a
 * HEIC would decode to `null`, so those devices get the open-in-another-app
 * fallback rather than a broken viewer.
 *
 * ⚠ A camera raw is never opened in-app here: the viewer decodes the whole file, and a
 * raw is routinely 45–60 MP. It keeps the open-in-another-app route it had before raw
 * was an image (`desktop-windows-port.md` §3.13).
 */
actual fun isImagePreviewSupported(fileName: String): Boolean {
    if (isCameraRawName(fileName)) return false
    val extension = fileName.substringAfterLast('.', "").lowercase()
    val needsHeif = extension == "heic" || extension == "heif"
    return !needsHeif || Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
}
