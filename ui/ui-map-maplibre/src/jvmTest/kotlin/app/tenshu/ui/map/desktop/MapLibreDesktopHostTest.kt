package app.tenshu.ui.map.desktop

import org.jetbrains.skiko.GraphicsApi
import org.maplibre.compose.map.RenderBackend
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MapLibreDesktopHostTest {
    private val macArm = MapLibreDesktopHost("Mac OS X", "aarch64", 25)
    private val linuxArm = MapLibreDesktopHost("Linux", "aarch64", 25)
    private val linuxX64 = MapLibreDesktopHost("Linux", "amd64", 25)
    private val windowsX64 = MapLibreDesktopHost("Windows 11", "amd64", 25)

    @Test
    fun rendersOnAppleSiliconLinuxAndWindowsX64_notOnIntelMacsOrWindowsArm() {
        assertTrue(macArm.rendersHere())
        assertTrue(linuxArm.rendersHere())
        assertTrue(linuxX64.rendersHere())
        assertTrue(windowsX64.rendersHere())
        assertFalse(MapLibreDesktopHost("Mac OS X", "x86_64", 25).rendersHere())
        // No Windows arm64 runtime is bundled.
        assertFalse(MapLibreDesktopHost("Windows 11", "aarch64", 25).rendersHere())
        assertFalse(MapLibreDesktopHost("FreeBSD", "amd64", 25).rendersHere())
    }

    @Test
    fun needsTheForeignFunctionApi() {
        assertFalse(linuxX64.copy(javaFeature = 21).rendersHere())
        assertFalse(windowsX64.copy(javaFeature = 21).rendersHere())
        assertTrue(linuxX64.copy(javaFeature = MapLibreDesktopHost.MINIMUM_JAVA).rendersHere())
    }

    @Test
    fun presentsOnlyIntoTheWindowsOwnGraphicsApi() {
        assertTrue(macArm.presentsInto(GraphicsApi.METAL))
        assertFalse(macArm.presentsInto(GraphicsApi.OPENGL))
        assertTrue(linuxX64.presentsInto(GraphicsApi.OPENGL))
        assertFalse(linuxX64.presentsInto(GraphicsApi.METAL))
        assertFalse(macArm.presentsInto(null))
    }

    /**
     * The library bridges a Windows window from Direct3D 12 only, whichever backend the engine draws with: a window
     * forced to OpenGL (`skiko.renderApi=OPENGL`) or ANGLE would get a blank map, so it gets none.
     */
    @Test
    fun windowsPresentsOnlyIntoDirect3D() {
        assertTrue(windowsX64.presentsInto(GraphicsApi.DIRECT3D))
        for (other in listOf(GraphicsApi.OPENGL, GraphicsApi.ANGLE, GraphicsApi.VULKAN, null)) {
            assertFalse(windowsX64.presentsInto(other), "$other")
        }
    }

    /**
     * The engine's own default on Linux is Vulkan (0.22), which a Linux Compose window is not given. On Windows
     * Vulkan is named: OpenGL there copies every frame through system memory.
     */
    @Test
    fun drawsWithTheBackendTheWindowPresents() {
        assertEquals(RenderBackend.Metal, macArm.renderBackend())
        assertEquals(RenderBackend.OpenGl, linuxArm.renderBackend())
        assertEquals(RenderBackend.OpenGl, linuxX64.renderBackend())
        assertEquals(RenderBackend.Vulkan, windowsX64.renderBackend())
        assertNull(MapLibreDesktopHost("FreeBSD", "amd64", 25).renderBackend())
    }

    /** Skiko draws a window in software when it finds no usable GPU: no map, never a blank one. */
    @Test
    fun aSoftwareWindowGetsNoMap() {
        for (software in listOf(GraphicsApi.SOFTWARE_FAST, GraphicsApi.SOFTWARE_COMPAT)) {
            assertFalse(linuxX64.presentsInto(software))
            assertFalse(macArm.presentsInto(software))
            assertFalse(windowsX64.presentsInto(software))
        }
    }
}
