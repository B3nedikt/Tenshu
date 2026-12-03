package app.tenshu.control.lifecycle

import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * The two Windows defects of `docs/proposals/desktop-windows-port.md` §3.4: a close-to-tray with no
 * tray stranded Control, and a start-at-login switch with no mechanism reported itself on.
 */
class DesktopShellSupportTest {

    private val agents = Files.createTempDirectory("launch-agents").toFile()

    @AfterTest
    fun cleanUp() {
        agents.deleteRecursively()
    }

    @Test
    fun macOsHasTheAgentTrayAndTheOnlyStartAtLoginMechanism() {
        assertEquals(
            DesktopShellSupport(trayAvailable = true, startAtLoginAvailable = true, inProcessTray = false),
            DesktopShellSupport.forOs("Mac OS X"),
        )
        // The Swift agent does not depend on AWT's answer.
        assertEquals(
            DesktopShellSupport(trayAvailable = true, startAtLoginAvailable = true, inProcessTray = false),
            DesktopShellSupport.forOs("Mac OS X", systemTraySupported = false),
        )
    }

    /** ⚠⚠ Never `inProcessTray` on macOS, or a second icon joins the Swift agent's. */
    @Test
    fun windowsDrawsItsOwnTrayAndStartsAtLoginOnlyInsideThePackage() {
        // A dev run: no packaged agent, so no startup task to toggle.
        assertEquals(
            DesktopShellSupport(trayAvailable = true, startAtLoginAvailable = false, inProcessTray = true),
            DesktopShellSupport.forOs("Windows 11", systemTraySupported = true),
        )
        assertEquals(
            DesktopShellSupport(trayAvailable = true, startAtLoginAvailable = true, inProcessTray = true),
            DesktopShellSupport.forOs("Windows 11", systemTraySupported = true, windowsStartupTask = true),
        )
    }

    /** The startup task is a Windows mechanism; claiming it elsewhere must change nothing. */
    @Test
    fun theStartupTaskFlagIsIgnoredOffWindows() {
        assertEquals(DesktopShellSupport(false, false, false), DesktopShellSupport.forOs("Linux", windowsStartupTask = true))
    }

    /** A headless JVM or a shell without a notification area: no tray, so close must quit. */
    @Test
    fun windowsWithoutASystemTrayHasNoTray() {
        assertEquals(DesktopShellSupport(false, false, false), DesktopShellSupport.forOs("Windows 11", systemTraySupported = false))
    }

    @Test
    fun linuxAndUnknownOsesHaveNeither() {
        assertEquals(DesktopShellSupport(false, false, false), DesktopShellSupport.forOs("Linux"))
        assertEquals(DesktopShellSupport(false, false, false), DesktopShellSupport.forOs(""))
    }

    /**
     * Linux has a tray only where a StatusNotifierItem host is on the session bus, and it is this
     * process's own item, not the Compose `Tray`. ⚠⚠ AWT's answer must not switch it on: on Ubuntu
     * AWT reports a system tray that draws a clipped icon (`desktop-linux-port.md` §8.1).
     */
    @Test
    fun linuxHasATrayOnlyWhereAStatusNotifierHostIsOnTheBus() {
        assertEquals(
            DesktopShellSupport(trayAvailable = true, startAtLoginAvailable = false, inProcessTray = false, statusNotifierTray = true),
            DesktopShellSupport.forOs("Linux", statusNotifierHost = true),
        )
        // AWT says yes, the bus says no: still no tray, so close quits.
        assertEquals(
            DesktopShellSupport(false, false, false),
            DesktopShellSupport.forOs("Linux", systemTraySupported = true, statusNotifierHost = false),
        )
    }

    /**
     * Linux starts at login through an autostart entry that names the packaged launcher, so only a
     * packaged build offers it (`desktop-linux-port.md` §3.3). ⚠ It does not depend on the tray: a
     * login start opens the window, so it is offered on a desktop without a tray host too.
     */
    @Test
    fun linuxStartsAtLoginOnlyInAPackagedBuild() {
        // A developer run: no launcher an entry could name.
        assertFalse(DesktopShellSupport.forOs("Linux", statusNotifierHost = true).startAtLoginAvailable)
        assertEquals(
            DesktopShellSupport(trayAvailable = false, startAtLoginAvailable = true),
            DesktopShellSupport.forOs("Linux", linuxAutostart = true),
        )
        assertEquals(
            DesktopShellSupport(trayAvailable = true, startAtLoginAvailable = true, statusNotifierTray = true),
            DesktopShellSupport.forOs("Linux", statusNotifierHost = true, linuxAutostart = true),
        )
    }

    /** The autostart entry is a Linux mechanism; claiming it elsewhere must change nothing. */
    @Test
    fun theAutostartEntryIsIgnoredOffLinux() {
        assertEquals(DesktopShellSupport.forOs("Mac OS X"), DesktopShellSupport.forOs("Mac OS X", linuxAutostart = true))
        assertEquals(
            DesktopShellSupport.forOs("Windows 11", systemTraySupported = true),
            DesktopShellSupport.forOs("Windows 11", systemTraySupported = true, linuxAutostart = true),
        )
        assertEquals(DesktopShellSupport(false, false, false), DesktopShellSupport.forOs("", linuxAutostart = true))
    }

    /** A host on the bus is a Linux fact; claiming one elsewhere must not add a second tray. */
    @Test
    fun theStatusNotifierHostIsIgnoredOffLinux() {
        assertEquals(DesktopShellSupport.forOs("Mac OS X"), DesktopShellSupport.forOs("Mac OS X", statusNotifierHost = true))
        assertEquals(
            DesktopShellSupport.forOs("Windows 11", systemTraySupported = true),
            DesktopShellSupport.forOs("Windows 11", systemTraySupported = true, statusNotifierHost = true),
        )
        assertFalse(DesktopShellSupport.forOs("Windows 11", systemTraySupported = false, statusNotifierHost = true).trayAvailable)
    }

    /** ⚠⚠ The lie to rule out: `enable()` writing a plist nobody reads and `isAutostartEnabled()` then saying yes. */
    @Test
    fun anUnsupportedOsNeitherWritesALaunchAgentNorReportsOne() {
        val manager = DesktopStartAtLoginManager(
            daemonExecutablePath = "C:\\Program Files\\Tenshu\\TenshuControl.exe",
            daemonAgent = LaunchAgentManager.forDaemon(agents),
            trayAgent = LaunchAgentManager.forTray(agents),
            supported = false,
        )

        assertFalse(manager.enable())
        assertFalse(manager.isAutostartEnabled())
        assertFalse(manager.isApprovalRequired())
        assertEquals(emptyList(), agents.list()?.toList().orEmpty(), "no plist may be written")
    }
}
