package app.tenshu.ui.map.desktop

import java.nio.file.Files
import java.nio.file.Path
import org.maplibre.nativeffi.loadNativeLibrary

/**
 * Loads the engine's native library from where a packaged app staged it, before the engine looks for it.
 *
 * ⚠⚠ Packaging moves `libmaplibre-native-c` out of its jar and into the app (`scripts/linux_stage_natives.py`
 * on Linux, `embedMasNativeLibraries` in `gradle/desktop-app-signing.gradle.kts` on macOS) and names the file
 * in [PROPERTY]. Up to maplibre-compose 0.21 the engine read `org.maplibre.nativeffi.library.path` itself;
 * the 0.22 loader (`maplibre-native-ffi` 0.202612.x) does not, and without a copy on the classpath it falls
 * back to `java.library.path`. So the app hands the staged file to the engine's explicit loader here.
 *
 * Unset (a dev run, a test): nothing happens, and the engine extracts its library from the runtime jar into
 * its own user cache. Set to a file that is not there: this throws, so a broken package shows "Map not
 * available" rather than loading a library from anywhere else.
 */
internal object StagedMapLibreNative {
    const val PROPERTY = "tenshu.maplibre.library"

    fun load() = load(System.getProperty(PROPERTY), ::loadNativeLibrary)

    internal fun load(path: String?, loader: (Path) -> Unit) {
        if (path.isNullOrBlank()) return
        val file = Path.of(path)
        check(Files.isRegularFile(file)) { "$PROPERTY names $path, which is not a file" }
        loader(file)
    }
}
