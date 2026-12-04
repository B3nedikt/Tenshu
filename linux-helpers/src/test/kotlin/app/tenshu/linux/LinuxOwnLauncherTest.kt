package app.tenshu.linux

import org.junit.Assume.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

/** A process telling that its own launcher was replaced, over a fixture tree. */
class LinuxOwnLauncherTest {

    private val fixture: InstallFixture? = if (InstallFixture.supported) InstallFixture() else null

    private fun posixFixture(): InstallFixture {
        assumeTrue("needs POSIX owners and modes", fixture != null)
        return fixture!!
    }

    @AfterTest
    fun cleanUp() {
        fixture?.close()
    }

    /**
     * What the kernel shows after `dpkg` renamed a new launcher over the running one: the link's text
     * gains the suffix, and following the link still reaches the old file ([oldImage]).
     */
    private fun InstallFixture.own(exe: String? = launcher.toString(), oldImage: Path? = null): LinuxOwnLauncher {
        val files = proc()
        val entries = object : LinuxProcEntries by files {
            override fun exe(pid: Int): Path? = exe?.let { Path.of(it) }
            override fun runningImage(pid: Int): Path = oldImage ?: files.runningImage(pid)
        }
        return LinuxOwnLauncher(entries, pid, installRoot)
    }

    /** Replaces the launcher the way a package upgrade does: a new file renamed over the old name. */
    private fun InstallFixture.upgrade(content: String = "#!launcher 2"): Path {
        val kept = Files.move(launcher, base.resolve("old-image"))
        val incoming = file(binDir.resolve("TenshuDrive.dpkg-new"), content)
        Files.move(incoming, launcher, StandardCopyOption.ATOMIC_MOVE)
        return kept
    }

    @Test
    fun aProcessRunningTheInstalledLauncherIsCurrent() {
        val f = posixFixture()
        assertEquals(LinuxOwnLauncher.State.Current, f.own().state())
    }

    @Test
    fun aLauncherRenamedOverTheRunningOneIsReplaced_andNamesTheNewFile() {
        val f = posixFixture()
        val old = f.upgrade()
        val state = assertIs<LinuxOwnLauncher.State.Replaced>(f.own(exe = "${f.launcher} (deleted)", oldImage = old).state())
        assertEquals(f.launcher, state.launcher)
    }

    /** The suffix is the kernel's word. A link that lost it but reaches another file says the same. */
    @Test
    fun aRunningImageThatIsNotTheFileAtThePathIsReplaced_withoutTheSuffix() {
        val f = posixFixture()
        val old = f.upgrade()
        assertIs<LinuxOwnLauncher.State.Replaced>(f.own(oldImage = old).state())
    }

    @Test
    fun theIdentityChangesWhenTheNewLauncherIsWrittenAgain() {
        val f = posixFixture()
        val old = f.upgrade()
        val own = f.own(exe = "${f.launcher} (deleted)", oldImage = old)
        val first = assertIs<LinuxOwnLauncher.State.Replaced>(own.state())
        assertEquals(first, own.state(), "an untouched launcher keeps its identity")
        Files.delete(f.launcher)
        f.file(f.binDir.resolve("TenshuDrive"), "#!launcher 3, longer")
        assertNotEquals(first.identity, assertIs<LinuxOwnLauncher.State.Replaced>(own.state()).identity)
    }

    @Test
    fun aLauncherThatIsGoneIsRemoved() {
        val f = posixFixture()
        val old = Files.move(f.launcher, f.base.resolve("old-image"))
        assertEquals(LinuxOwnLauncher.State.Removed, f.own(exe = "${f.launcher} (deleted)", oldImage = old).state())
    }

    /** Whatever replaced the name has to be a file something can start. */
    @Test
    fun aDirectoryOrALinkAtThePathIsRemoved_notReplaced() {
        val f = posixFixture()
        val old = Files.move(f.launcher, f.base.resolve("old-image"))
        Files.createDirectory(f.launcher)
        assertEquals(LinuxOwnLauncher.State.Removed, f.own(exe = "${f.launcher} (deleted)", oldImage = old).state())
        Files.delete(f.launcher)
        Files.createSymbolicLink(f.launcher, old)
        assertEquals(LinuxOwnLauncher.State.Removed, f.own(exe = "${f.launcher} (deleted)", oldImage = old).state())
    }

    @Test
    fun aProcessStartedOutsideTheInstallRootIsNotInstalled_replacedOrNot() {
        val f = posixFixture()
        val elsewhere = f.file(f.base.resolve("java"), "#!java")
        assertEquals(LinuxOwnLauncher.State.NotInstalled, f.own(exe = elsewhere.toString()).state())
        assertEquals(LinuxOwnLauncher.State.NotInstalled, f.own(exe = "$elsewhere (deleted)").state())
        assertEquals(LinuxOwnLauncher.State.NotInstalled, f.own(exe = "relative/TenshuDrive").state())
    }

    @Test
    fun anUnreadableEntryIsNotInstalled() {
        val f = posixFixture()
        val entries = object : LinuxProcEntries by f.proc() {
            override fun exe(pid: Int): Path? = null
        }
        assertEquals(LinuxOwnLauncher.State.NotInstalled, LinuxOwnLauncher(entries, f.pid, f.installRoot).state())
    }
}
