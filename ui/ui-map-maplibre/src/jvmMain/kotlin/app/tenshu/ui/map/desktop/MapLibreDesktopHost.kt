package app.tenshu.ui.map.desktop

import org.jetbrains.skiko.GraphicsApi
import org.maplibre.compose.map.RenderBackend

/**
 * Where the MapLibre engine can draw, and into which windows (`photos-places-map.md` PM-0).
 *
 * The map draws into a texture that the window's own Skia context presents: Metal on Apple Silicon macOS,
 * OpenGL on Linux, Direct3D 12 on Windows, Skiko's default on each. ⚠⚠ The library bridges each OS from
 * exactly one window API, so a window Skiko draws any other way cannot present it and reports no style
 * failure, only a blank map: it gets "Map not available" instead. On Linux that is every machine whose only
 * OpenGL is Mesa's software `llvmpipe` (or `virgl`): Skiko refuses both and draws the window in software. On
 * Windows it is a window forced to OpenGL or ANGLE, or one Skiko fell back to software on.
 */
internal data class MapLibreDesktopHost(val os: String, val arch: String, val javaFeature: Int) {
    private val mac get() = os.startsWith("Mac", ignoreCase = true)
    private val linux get() = os.startsWith("Linux", ignoreCase = true)
    private val windows get() = os.startsWith("Windows", ignoreCase = true)

    /** Windows: x64 only, the one Windows runtime this module bundles. */
    fun rendersHere(): Boolean =
        (mac && arch == "aarch64" || linux || windows && arch == "amd64") && javaFeature >= MINIMUM_JAVA

    fun presentsInto(renderApi: GraphicsApi?): Boolean = when {
        mac -> renderApi == GraphicsApi.METAL
        linux -> renderApi == GraphicsApi.OPENGL
        windows -> renderApi == GraphicsApi.DIRECT3D
        else -> false
    }

    /**
     * The backend the engine draws with here. ⚠⚠ Since maplibre-compose 0.22 the backend is chosen per map, with
     * no fallback once chosen. 0.22 can bridge a Vulkan map into a Linux OpenGL window, but Linux stays on
     * OpenGL, as before 0.22, because that is the path that was run (PM-0), only LWJGL's OpenGL natives are
     * staged, and the packages declare no Vulkan loader.
     *
     * ⚠⚠ Windows is Vulkan, the library's own default there, named so it cannot drift. Its OpenGL producer cannot
     * share a texture with the window (the WGL pixel-format bug, `desktop-basemap-renderer.md` §11) and falls back
     * to copying every frame through system memory: hundreds of MiB more and a lower frame rate. A PC without a
     * Vulkan device gets "Map not available" instead ([WindowsVulkanProbe]), never that slow path.
     *
     * Null where no map renders.
     */
    fun renderBackend(): RenderBackend? = when {
        mac -> RenderBackend.Metal
        linux -> RenderBackend.OpenGl
        windows -> RenderBackend.Vulkan
        else -> null
    }

    companion object {
        /** The engine's binding uses `java.lang.foreign`, final in 22. */
        const val MINIMUM_JAVA = 22

        fun current() = MapLibreDesktopHost(
            os = System.getProperty("os.name").orEmpty(),
            arch = System.getProperty("os.arch").orEmpty(),
            javaFeature = Runtime.version().feature(),
        )
    }
}
