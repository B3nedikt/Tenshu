package app.tenshu.ui.map

import app.tenshu.diagnostics.Diagnostics
import app.tenshu.diagnostics.FileDiagnosticSink
import java.io.File
import org.tenshu.core.common.storage.DesktopAppPaths

/**
 * Installs the [Diagnostics] file sink for a map-bearing desktop app, once, at process start.
 *
 * ⚠⚠ Never in the shared App Group on a Mac: a `LogItem` message may carry paths or coordinates, and
 * every Tenshu app can read that directory. `user.home` is the app's own container when sandboxed.
 */
fun installDesktopDiagnostics() {
    Diagnostics.install(FileDiagnosticSink(desktopDiagnosticsFile()))
}

internal fun desktopDiagnosticsFile(
    appId: String = DesktopMapRendererControl.appId(),
    dataRootOverride: String? = System.getProperty(DesktopAppPaths.DIR_PROPERTY) ?: System.getenv(DesktopAppPaths.DIR_ENV),
    isMac: Boolean = System.getProperty("os.name").orEmpty().startsWith("Mac", ignoreCase = true),
    home: String = System.getProperty("user.home"),
): File = when {
    dataRootOverride != null -> File(dataRootOverride, "logs/$appId/diagnostics.log")
    isMac -> File(home, "Library/Logs/app.tenshu.$appId/diagnostics.log")
    else -> File(DesktopAppPaths.root(), "logs/$appId/diagnostics.log")
}
