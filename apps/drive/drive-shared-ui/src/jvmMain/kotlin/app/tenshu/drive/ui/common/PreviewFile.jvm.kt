package app.tenshu.drive.ui.common

import java.io.File

// Shared by android + desktop (both JVM).
actual fun readPreviewFile(filePath: String): ByteArray? = try {
    File(filePath).readBytes()
} catch (e: Throwable) {
    null
}
