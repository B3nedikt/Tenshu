package app.tenshu.linux

import org.junit.Assume.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The install-path rules against a fixture tree, one refusal per rule. POSIX hosts only: the rules
 * are owners and modes.
 */
class LinuxInstallLayoutTest {

    private val fixture: InstallFixture? = if (InstallFixture.supported) InstallFixture() else null

    /** Skips the test, by name, on a host without POSIX owners and modes (Windows). */
    private fun posixFixture(): InstallFixture {
        assumeTrue("needs POSIX owners and modes", fixture != null)
        return fixture!!
    }

    @AfterTest
    fun cleanUp() {
        fixture?.close()
    }

    private fun InstallFixture.resolve(
        exe: Path = launcher,
        runningImage: Path = procEntry.resolve("exe"),
        layout: LinuxInstallLayout = layout(),
    ) = layout.resolve(exe, runningImage)

    private fun InstallFixture.refusal(
        exe: Path = launcher,
        runningImage: Path = procEntry.resolve("exe"),
        layout: LinuxInstallLayout = layout(),
    ): String = assertIs<LinuxInstallLayout.Result.Refused>(resolve(exe, runningImage, layout)).reason

    @Test
    fun theLauncherOfAnInstalledAppResolvesToItsDirectoryName() {
        val f = posixFixture()
        val resolved = assertIs<LinuxInstallLayout.Result.Launcher>(f.resolve())
        assertEquals("drive", resolved.app)
        assertEquals(f.launcher, resolved.launcher)
    }

    @Test
    fun theProductionDefaultsAreTheRootOwnedInstallRoot_walkedFromTheFilesystemRoot() {
        assertEquals(Path.of("/opt/tenshu"), LinuxInstallLayout.DEFAULT_INSTALL_ROOT)
        val f = posixFixture()
        // With the defaults, the fixture's launcher is simply not under /opt/tenshu.
        assertTrue("is not under /opt/tenshu" in f.refusal(layout = LinuxInstallLayout()))
        // And a layout rooted at the fixture but walked from "/" meets /tmp (world-writable) or a
        // directory the test user owns on the way down, so uid 0 as the trusted owner refuses it
        // unless the test itself runs as root on a root-owned path.
        val fromRoot = LinuxInstallLayout(installRoot = f.installRoot)
        if (f.ownUid != 0) assertIs<LinuxInstallLayout.Result.Refused>(f.resolve(layout = fromRoot))
    }

    @Test
    fun anExecutableOutsideTheInstallRootIsRefused() {
        val f = posixFixture()
        val elsewhere = f.file(f.base.resolve("elsewhere"), "x")
        assertTrue("is not under" in f.refusal(exe = elsewhere, runningImage = elsewhere))
    }

    /** `/opt/tenshu-evil/...` shares a string prefix with the root, not a path prefix. */
    @Test
    fun aSiblingDirectoryWhoseNameStartsLikeTheRootIsRefused() {
        val f = posixFixture()
        val sibling = Files.createDirectories(f.base.resolve("opt/tenshu-evil/drive/bin"))
        val exe = f.file(sibling.resolve("TenshuDrive"), "x")
        assertTrue("is not under" in f.refusal(exe = exe, runningImage = exe))
    }

    /** ⚠⚠ The bundled runtime's own `java` is root-owned too, and runs any jar it is given. */
    @Test
    fun aBinaryDeeperInTheAppDirectoryIsNotALauncher() {
        val f = posixFixture()
        val runtimeBin = Files.createDirectories(f.appDir.resolve("lib/runtime/bin"))
        val java = f.file(runtimeBin.resolve("java"), "x")
        assertTrue("is not a launcher" in f.refusal(exe = java, runningImage = java))
    }

    @Test
    fun aBinaryBesideBinOrDirectlyInTheAppDirectoryIsNotALauncher() {
        val f = posixFixture()
        val direct = f.file(f.appDir.resolve("TenshuDrive"), "x")
        assertTrue("is not a launcher" in f.refusal(exe = direct, runningImage = direct))
        val lib = Files.createDirectories(f.appDir.resolve("lib"))
        val inLib = f.file(lib.resolve("TenshuDrive"), "x")
        assertTrue("is not a launcher" in f.refusal(exe = inLib, runningImage = inLib))
    }

    @Test
    fun aPathThatIsNotNormalIsRefused() {
        val f = posixFixture()
        val dotted = f.binDir.resolve("../bin/TenshuDrive")
        assertTrue("not an absolute, normal path" in f.refusal(exe = dotted))
        assertTrue("not an absolute, normal path" in f.refusal(exe = Path.of("opt/tenshu/drive/bin/TenshuDrive")))
    }

    @Test
    fun eachDirectoryOnThePathRefusesWhenGroupWritable() {
        val f = posixFixture()
        for (directory in listOf(f.base, f.base.resolve("opt"), f.installRoot, f.appDir, f.binDir)) {
            f.chmod(directory, "rwxrwxr-x")
            val reason = f.refusal()
            assertTrue("'$directory' is writable by group or others" in reason, reason)
            f.chmod(directory, "rwxr-xr-x")
        }
        assertIs<LinuxInstallLayout.Result.Launcher>(f.resolve())
    }

    @Test
    fun eachDirectoryOnThePathRefusesWhenWorldWritable_stickyOrNot() {
        val f = posixFixture()
        for (directory in listOf(f.installRoot, f.appDir, f.binDir)) {
            f.chmod(directory, "rwxr-xrwx")
            assertTrue("'$directory' is writable by group or others" in f.refusal())
            f.chmod(directory, "rwxr-xr-x")
        }
        // The sticky bit (1777, like /tmp) stops deleting others' files, not creating new ones.
        Files.setAttribute(f.binDir, "unix:mode", 0x3FF) // 0o1777
        assertTrue("writable by group or others" in f.refusal())
    }

    @Test
    fun aWritableLauncherIsRefused() {
        val f = posixFixture()
        f.chmod(f.launcher, "rwxrwxr-x")
        assertTrue("'${f.launcher}' is writable by group or others" in f.refusal())
        f.chmod(f.launcher, "rwxr-xrwx")
        assertTrue("'${f.launcher}' is writable by group or others" in f.refusal())
    }

    /** Everything is the test's own, so trusting any other uid refuses at the first directory. */
    @Test
    fun aPathNotOwnedByTheTrustedUidIsRefused() {
        val f = posixFixture()
        val reason = f.refusal(layout = f.layout(trustedOwnerUid = f.ownUid + 1))
        assertTrue("is owned by uid ${f.ownUid}, not by uid ${f.ownUid + 1}" in reason, reason)
    }

    /**
     * Each component on its own. Only root may give a file away, so this runs where the suite runs
     * as root (a container) and is skipped elsewhere; the test above covers the rule for every user.
     */
    @Test
    fun eachComponentRefusesWhenOwnedByAnotherUser_whenTheSuiteRunsAsRoot() {
        val f = posixFixture()
        assumeTrue("only root may give a file to another user", f.ownUid == 0)
        val other = 54_321
        for (component in listOf(f.installRoot, f.appDir, f.binDir, f.launcher)) {
            Files.setAttribute(component, "unix:uid", other)
            val reason = f.refusal()
            assertTrue("'$component' is owned by uid $other, not by uid 0" in reason, reason)
            Files.setAttribute(component, "unix:uid", 0)
        }
        assertIs<LinuxInstallLayout.Result.Launcher>(f.resolve())
    }

    @Test
    fun aSymbolicLinkOnThePathIsRefused() {
        val f = posixFixture()
        // <root>/linked -> a directory the user controls: the text of the path still looks installed.
        val real = Files.createDirectories(f.base.resolve("home/drive/bin"))
        f.file(real.resolve("TenshuDrive"), "x")
        val linkedApp = Files.createSymbolicLink(f.installRoot.resolve("linked"), real.parent)
        val exe = linkedApp.resolve("bin/TenshuDrive")
        assertTrue("'$linkedApp' is a symbolic link" in f.refusal(exe = exe, runningImage = exe))
    }

    @Test
    fun aLauncherThatIsASymbolicLinkOrADirectoryIsRefused() {
        val f = posixFixture()
        val target = f.file(f.base.resolve("payload"), "x")
        val link = Files.createSymbolicLink(f.binDir.resolve("Linked"), target)
        assertTrue("'$link' is a symbolic link" in f.refusal(exe = link, runningImage = link))
        val directory = Files.createDirectories(f.binDir.resolve("Dir"))
        f.chmod(directory, "rwxr-xr-x")
        assertTrue("'$directory' is not a regular file" in f.refusal(exe = directory, runningImage = directory))
    }

    @Test
    fun aLauncherThatDoesNotExistIsRefused() {
        val f = posixFixture()
        val missing = f.binDir.resolve("Missing")
        assertTrue("cannot be inspected" in f.refusal(exe = missing, runningImage = missing))
    }

    /** What the kernel reports for a running binary whose file was replaced by an upgrade. */
    @Test
    fun aLauncherReplacedSinceItStartedIsRefused_andSaysToRestart() {
        val f = posixFixture()
        val deleted = f.binDir.resolve("TenshuDrive (deleted)")
        assertTrue("restart the app" in f.refusal(exe = deleted))
    }

    /**
     * ⚠⚠ The path a process reports and the image it runs are two things. The running image must be
     * the very file at that path, by inode, not something that merely carries its name.
     */
    @Test
    fun aRunningImageThatIsNotTheFileAtThatPathIsRefused() {
        val f = posixFixture()
        val impostor = f.file(f.base.resolve("impostor"), "#!impostor")
        assertTrue("the running image is not the file at" in f.refusal(exe = f.launcher, runningImage = impostor))
        // A hard link is the same file, and is what "same" has to mean: the inode, not the name.
        val hardLink = Files.createLink(f.base.resolve("hardlink"), f.launcher)
        assertIs<LinuxInstallLayout.Result.Launcher>(f.resolve(exe = f.launcher, runningImage = hardLink))
    }

    @Test
    fun aRunningImageThatCannotBeOpenedIsRefused() {
        val f = posixFixture()
        assertTrue("the running image is not the file at" in f.refusal(runningImage = f.base.resolve("gone")))
    }

    @Test
    fun theWalkMustStartAtAnAncestorOfTheInstallRoot() {
        assertFailsWith<IllegalArgumentException> {
            LinuxInstallLayout(installRoot = Path.of("/opt/tenshu"), checkedFrom = Path.of("/usr"))
        }
        assertFailsWith<IllegalArgumentException> { LinuxInstallLayout(installRoot = Path.of("opt/tenshu")) }
    }
}
