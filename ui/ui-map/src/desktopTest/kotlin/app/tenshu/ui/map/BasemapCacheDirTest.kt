package app.tenshu.ui.map

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

class BasemapCacheDirTest {
    @Test
    fun macKeepsTheAppsOwnLibraryCaches() =
        assertEquals(File("/Users/u/Library/Caches/app.tenshu.fit/basemap"), basemapCacheDir("fit", null, "Mac OS X", "/Users/u", null))

    @Test
    fun linuxUsesTheXdgCache_neverALibraryFolder() {
        assertEquals(File("/home/u/.cache/app.tenshu.fit/basemap"), basemapCacheDir("fit", null, "Linux", "/home/u", null))
        assertEquals(File("/xdg/app.tenshu.fit/basemap"), basemapCacheDir("fit", null, "Linux", "/home/u", "/xdg"))
        assertEquals(File("/home/u/.cache/app.tenshu.fit/basemap"), basemapCacheDir("fit", null, "Linux", "/home/u", "relative"))
    }

    /** `%LOCALAPPDATA%`, which MSIX redirects into the package: never the shared `~\.tenshu`. */
    @Test
    fun windowsUsesLocalAppData_neverALibraryFolder() {
        assertEquals(
            File(File("C:/Users/u/AppData/Local", "Tenshu"), "app.tenshu.fit/basemap"),
            basemapCacheDir("fit", null, "Windows 11", "C:/Users/u", null, "C:/Users/u/AppData/Local"),
        )
        assertEquals(
            File(File(File("C:/Users/u", "AppData/Local").path, "Tenshu"), "app.tenshu.fit/basemap"),
            basemapCacheDir("fit", null, "Windows 11", "C:/Users/u", null, null),
        )
    }

    @Test
    fun anOverrideWinsEverywhere() =
        assertEquals(File("/d/caches/fit/basemap"), basemapCacheDir("fit", "/d", "Linux", "/home/u", "/xdg"))
}
