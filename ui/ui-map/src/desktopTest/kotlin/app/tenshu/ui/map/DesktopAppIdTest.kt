package app.tenshu.ui.map

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** The per-app key for the map cache, the renderer election and the diagnostics log. */
class DesktopAppIdTest {
    @Test
    fun aPackagedLauncherIsNamedByItsOwnFileName() {
        assertEquals("TenshuFit", DesktopMapRendererControl.appIdOf("/Applications/Tenshu Fit.app/Contents/MacOS/TenshuFit", null))
        assertEquals("TenshuFit", DesktopMapRendererControl.appIdOf("/opt/tenshu/fit/bin/TenshuFit", null))
        assertEquals(
            "TenshuPhotos",
            DesktopMapRendererControl.appIdOf("""C:\Program Files\WindowsApps\62647B3nedikt.TenshuPhotos_1.0.8.0_x64__x\TenshuPhotos.exe""", null),
        )
    }

    /** macOS and Linux paths have no `\` and no `.exe`, so their ids are what they were before Windows was handled. */
    @Test
    fun macAndLinuxIdsAreUnchanged() {
        assertEquals("TenshuMaps", DesktopMapRendererControl.appIdOf("/Applications/Tenshu Maps.app/Contents/MacOS/TenshuMaps", "maps-dev"))
        assertEquals("tenshu-timeline", DesktopMapRendererControl.appIdOf("/opt/tenshu-timeline/bin/tenshu-timeline", null))
        assertEquals("fit-dev", DesktopMapRendererControl.appIdOf("/Library/Java/JavaVirtualMachines/jdk-25/Contents/Home/bin/java", "fit-dev"))
    }

    @Test
    fun aDevRunFallsThroughToItsProperty_onWindowsToo() {
        assertEquals("photos-dev", DesktopMapRendererControl.appIdOf("/usr/lib/jvm/25/bin/java", "photos-dev"))
        assertEquals("photos-dev", DesktopMapRendererControl.appIdOf("""C:\Program Files\Android\jbr\bin\java.exe""", "photos-dev"))
        assertEquals("desktop", DesktopMapRendererControl.appIdOf(null, null))
        assertEquals("photos-dev", DesktopMapRendererControl.appIdOf("""C:\JDK\BIN\JAVA.EXE""", "photos-dev"))
        assertEquals("TenshuFit", DesktopMapRendererControl.appIdOf("""C:\Apps\TenshuFit.EXE""", null))
    }

    /** The diagnostics log of a packaged Windows app sits under `logs/<launcher name>/`, not its install path. */
    @Test
    fun aWindowsLogIsFiledUnderTheLauncherName() {
        val id = DesktopMapRendererControl.appIdOf("""C:\Program Files\WindowsApps\62647B3nedikt.TenshuFit_1.0.8.0_x64__x\TenshuFit.exe""", null)
        assertEquals(
            File("D:/data", "logs/TenshuFit/diagnostics.log"),
            desktopDiagnosticsFile(appId = id, dataRootOverride = "D:/data", isMac = false, home = "C:/Users/u"),
        )
    }
}
