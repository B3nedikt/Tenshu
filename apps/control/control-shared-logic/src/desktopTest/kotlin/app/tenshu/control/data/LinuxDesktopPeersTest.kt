package app.tenshu.control.data

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The Linux half of `control-app-catalogue.md` C2 (`desktop-linux-port.md` §3.1). */
class LinuxDesktopPeersTest {

    @Test
    fun everyDeclaredInstallDirectoryIsAdmissible_andResolvesToItsApp() {
        val declared = BundledAppCatalogue.apps.flatMap { app ->
            app.clients.filterIsInstance<ClientBinding.LinuxInstallDir>().map { it.directory to app.appId }
        }
        assertTrue(declared.isNotEmpty(), "Drive declares a Linux install directory")
        declared.forEach { (directory, appId) ->
            assertTrue(directory in FirstPartyDesktopPeers.LINUX_INSTALL_DIRS, "$directory must be admissible")
            // What the gate attests is the directory name, and registration looks the app up by it.
            assertEquals(appId, BundledAppCatalogue.appIdByClientId[directory])
        }
        assertTrue(("drive" to "app.tenshu.drive") in declared)
    }

    /**
     * ⚠⚠ The directory **is** the identity: whoever is installed in `/opt/tenshu/maps` gets the
     * permissions of the catalogue entry that names `maps`. An entry naming another app's directory
     * would hand that app this one's permissions, and the test above would not see it, because it
     * takes the expected app from the entry it checks.
     */
    @Test
    fun everyInstallDirectoryIsItsOwnAppsName() {
        for (app in BundledAppCatalogue.apps) {
            for (binding in app.clients.filterIsInstance<ClientBinding.LinuxInstallDir>()) {
                assertEquals(app.appId.removePrefix("app.tenshu."), binding.directory, "${app.appId} names another app's directory")
            }
        }
    }

    /**
     * ⚠⚠ The packages keep the shared runtime and the shared files in `/opt/tenshu/runtime` and
     * `/opt/tenshu/common` (`scripts/linux_share_files.py`). An app of either name would make that
     * directory a peer's install directory.
     */
    @Test
    fun noAppIsNamedLikeASharedDirectory() {
        for (reserved in listOf("runtime", "common")) {
            assertFalse(reserved in FirstPartyDesktopPeers.LINUX_BRIDGE_DIRS, "$reserved must never be admitted")
        }
    }

    /** A packaged app Control does not know is refused by its gate, and a known one without a package is a promise. */
    @Test
    fun theCatalogueNamesExactlyThePackagedApps() {
        var root: File? = File(System.getProperty("user.dir")).absoluteFile
        while (root != null && !File(root, "settings.gradle.kts").isFile) root = root.parentFile
        // An app's directory is the one with a desktop entry; `keyring` is the repository key's package.
        val packaged = File(checkNotNull(root), "packaging/linux").listFiles { file ->
            file.isDirectory && file.listFiles { entry -> entry.name.endsWith(".desktop") }.orEmpty().isNotEmpty()
        }.orEmpty().map { it.name }.toSet()
        assertTrue(FirstPartyDesktopPeers.LINUX_CONTROL_DIRS.all { it in packaged }, "Control is packaged")
        assertEquals(packaged - FirstPartyDesktopPeers.LINUX_CONTROL_DIRS, FirstPartyDesktopPeers.LINUX_INSTALL_DIRS)
    }

    /** ⚠ Control is bridge-only: it must never register as an app on ipc.sock. */
    @Test
    fun controlIsAdmittedToTheBridgeOnly() {
        FirstPartyDesktopPeers.LINUX_CONTROL_DIRS.forEach {
            assertFalse(it in FirstPartyDesktopPeers.LINUX_INSTALL_DIRS, "$it must not reach ipc.sock")
            assertTrue(it in FirstPartyDesktopPeers.LINUX_BRIDGE_DIRS)
        }
    }

    @Test
    fun anAppWithoutALinuxBindingIsNotAdmissible() {
        val apps = listOf(
            FirstPartyApp(BundledAppManifestSource.DRIVE_MANIFEST, listOf(ClientBinding.LinuxInstallDir("example"))),
            FirstPartyApp(BundledAppManifestSource.FIT_MANIFEST, listOf(ClientBinding.MacCodeSignature("app.tenshu.fit.ios"))),
        )
        assertEquals(setOf("example"), linuxInstallDirsOf(apps))
    }

    /** A directory name, a Windows package name and a macOS identifier must never be confused for one another. */
    @Test
    fun linuxIdentitiesOverlapNeitherMacNorWindowsOnes() {
        val linux = FirstPartyDesktopPeers.LINUX_BRIDGE_DIRS
        assertTrue((linux intersect FirstPartyDesktopPeers.BRIDGE_IDENTIFIERS).isEmpty())
        assertTrue((linux intersect FirstPartyDesktopPeers.WINDOWS_BRIDGE_PACKAGES).isEmpty())
    }

    /**
     * The name becomes one path component under the install root, compared whole. Anything that could
     * be read as more than one component, or as a relative step, has no business here.
     */
    @Test
    fun everyInstallDirectoryIsOnePlainPathComponent() {
        for (directory in FirstPartyDesktopPeers.LINUX_BRIDGE_DIRS) {
            assertTrue(Regex("[a-z][a-z0-9-]*").matches(directory), "'$directory'")
        }
    }
}
