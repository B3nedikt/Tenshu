package app.tenshu.control.lifecycle

import app.tenshu.control.lifecycle.LinuxAutostartEntry.State
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue

/**
 * Start at login on Linux (desktop-linux-port.md §3.3): the autostart entry Control writes and
 * removes, over a temporary directory. Nothing here needs Linux or a desktop session; that the
 * session then runs the entry at login is a device check.
 */
class LinuxAutostartEntryTest {

    private val root: Path = Files.createTempDirectory("tenshu-autostart")
    private val directory: Path = root.resolve("config").resolve("autostart")
    private val entry = entryFor(LAUNCHER)

    /** ⚠ Not `deleteRecursively()`: that follows a link to a directory and empties what it points at. */
    @AfterTest
    fun cleanUp() {
        Files.walkFileTree(
            root,
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.delete(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    Files.delete(dir)
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    @Test
    fun turningItOnWritesTheEntryAndTurningItOffRemovesIt() {
        assertEquals(State.ABSENT, entry.state())

        assertEquals(State.ENABLED, entry.enable())
        assertEquals(directory.resolve("app.tenshu.control.desktop"), entry.file)
        assertEquals(
            """
            [Desktop Entry]
            Type=Application
            Name=Tenshu Control
            Comment=Sync for your Tenshu apps
            Comment[de]=Sync für deine Tenshu-Apps
            Exec="/opt/tenshu/control/bin/TenshuControl"
            TryExec=/opt/tenshu/control/bin/TenshuControl
            Terminal=false
            X-GNOME-Autostart-enabled=true

            """.trimIndent(),
            Files.readString(entry.file),
        )
        assertEquals(State.ENABLED, entry.state())

        assertEquals(State.ABSENT, entry.disable())
        assertFalse(Files.exists(entry.file, LinkOption.NOFOLLOW_LINKS))
    }

    /** The rename is the write: nothing but the entry may be left in a directory the session scans. */
    @Test
    fun noTemporaryFileIsLeftBeside() {
        entry.enable()
        entry.enable()
        assertEquals(listOf("app.tenshu.control.desktop"), names(directory))
    }

    @Test
    fun aLauncherPathWithASpaceIsOneQuotedArgument() {
        val launcher = "/opt/My Apps/tenshu control/bin/TenshuControl"
        assertEquals("\"/opt/My Apps/tenshu control/bin/TenshuControl\"", LinuxAutostartEntry.execValue(launcher))

        val spaced = entryFor(launcher)
        assertEquals(State.ENABLED, spaced.enable())
        assertTrue(Files.readString(spaced.file).contains("\nExec=\"/opt/My Apps/tenshu control/bin/TenshuControl\"\n"))
        // ⚠ The same file is not "on" for the launcher whose path is its first word.
        assertEquals(State.FOREIGN, entryFor("/opt/My").state())
    }

    /**
     * The specification's own examples: inside quotes `"`, `` ` ``, `$` and `\` take a backslash, the
     * string value doubles every backslash again, and a literal `%` is `%%`.
     */
    @Test
    fun execEscapesWhatTheSpecificationReserves() {
        assertEquals("\"/a\\\\\$b\"", LinuxAutostartEntry.execValue("/a\$b"))
        assertEquals("\"/a\\\\\\\\b\"", LinuxAutostartEntry.execValue("/a\\b"))
        assertEquals("\"/a\\\\\"b\"", LinuxAutostartEntry.execValue("/a\"b"))
        assertEquals("\"/a\\\\`b\"", LinuxAutostartEntry.execValue("/a`b"))
        assertEquals("\"/100%%/b\"", LinuxAutostartEntry.execValue("/100%/b"))
    }

    /** `TryExec` and `Icon` are plain string values: no quotes, but a backslash and an outer space are escaped. */
    @Test
    fun aPathAsAPlainValueKeepsItsBackslashesAndOuterSpaces() {
        assertEquals("/opt/My Apps/bin/TenshuControl", LinuxAutostartEntry.stringValue("/opt/My Apps/bin/TenshuControl"))
        assertEquals("/a\\\\b", LinuxAutostartEntry.stringValue("/a\\b"))
        assertEquals("/ends with a space\\s", LinuxAutostartEntry.stringValue("/ends with a space "))
        assertEquals("\\sstarts/with one", LinuxAutostartEntry.stringValue(" starts/with one"))
    }

    @Test
    fun everyAwkwardLauncherPathReadsBackAsItself() {
        val launchers = listOf(
            "/opt/tenshu/control/bin/TenshuControl",
            "/home/zoë/Programme für mich/bin/TenshuControl",
            "/a\$HOME/`id`/\"q\"/b\\s\\n/100%/it's;(x)&<y>|~*?#/TenshuControl",
            "/trailing backslash\\",
        )
        for (launcher in launchers) {
            assertEquals(launcher, LinuxAutostartEntry.firstExecArgument(LinuxAutostartEntry.execValue(launcher)), launcher)
            val awkward = entryFor(launcher)
            assertEquals(State.ENABLED, awkward.enable(), launcher)
            assertEquals(State.ABSENT, awkward.disable(), launcher)
        }
    }

    /** ⚠⚠ Another copy of Control wrote it: this one's switch must not read as on, and off must not remove it. */
    @Test
    fun anEntryThatNamesAnotherLauncherIsNotOn() {
        val other = entryFor("/home/me/build/TenshuControl/bin/TenshuControl")
        assertEquals(State.ENABLED, other.enable())
        val theirs = Files.readString(other.file)

        assertEquals(State.FOREIGN, entry.state())
        assertEquals(State.FOREIGN, entry.disable())
        assertEquals(theirs, Files.readString(entry.file), "turning this one off must leave the other's entry")

        // Turning this one on is a request to start this launcher: the entry is replaced.
        assertEquals(State.ENABLED, entry.enable())
        assertEquals(State.FOREIGN, other.state())
    }

    @Test
    fun whatStartsIsTheFirstArgumentOfExec() {
        // Hand-written, unquoted, with arguments after it: still this launcher.
        write("[Desktop Entry]\nType=Application\nExec = $LAUNCHER --verbose %U\n")
        assertEquals(State.ENABLED, entry.state())
        // Wrapped: what the session runs is `env`, and what that does is not for the switch to vouch for.
        write("[Desktop Entry]\nType=Application\nExec=env LD_PRELOAD=/tmp/x.so \"$LAUNCHER\"\n")
        assertEquals(State.FOREIGN, entry.state())
        // A longer path that only starts with ours.
        write("[Desktop Entry]\nType=Application\nExec=\"$LAUNCHER.old\"\n")
        assertEquals(State.FOREIGN, entry.state())
        write("[Desktop Entry]\nType=Application\nExec=\"$LAUNCHER\"x\n")
        assertEquals(State.FOREIGN, entry.state())
        // A quote that never closes.
        write("[Desktop Entry]\nType=Application\nExec=\"$LAUNCHER\n")
        assertEquals(State.FOREIGN, entry.state())
    }

    @Test
    fun onlyTheDesktopEntryGroupOfAnApplicationCounts() {
        write("[Desktop Action Other]\nType=Application\nExec=\"$LAUNCHER\"\n")
        assertEquals(State.FOREIGN, entry.state())
        write("[Desktop Entry]\nType=Link\nExec=\"$LAUNCHER\"\n")
        assertEquals(State.FOREIGN, entry.state())
        write("[Desktop Entry]\nType=Application\nName=No exec\n")
        assertEquals(State.FOREIGN, entry.state())
        write("# a comment\n\n[Desktop Entry]\nExec=/usr/bin/other\n[Desktop Action Other]\nExec=\"$LAUNCHER\"\n")
        assertEquals(State.FOREIGN, entry.state())
        write("not a desktop file at all")
        assertEquals(State.FOREIGN, entry.state())
    }

    /**
     * The desktop's own Startup Applications switches an entry off by editing it, not by deleting it.
     * The switch shows that as off, turning it on rewrites the entry, and turning it off removes it.
     */
    @Test
    fun anEntrySwitchedOffInTheDesktopsSettingsIsOff() {
        entry.enable()
        val written = Files.readString(entry.file)

        Files.writeString(entry.file, written.replace("X-GNOME-Autostart-enabled=true", "X-GNOME-Autostart-enabled=false"))
        assertEquals(State.DISABLED, entry.state())
        assertEquals(State.ENABLED, entry.enable())

        Files.writeString(entry.file, written + "Hidden=true\n")
        assertEquals(State.DISABLED, entry.state())
        assertEquals(State.ABSENT, entry.disable())
    }

    /**
     * ⚠⚠ A link at the path is not ours even when what it points at names this launcher. It is never
     * read through, turning off leaves it, and turning on replaces the link, not the file behind it.
     */
    @Test
    fun aSymbolicLinkAtThePathIsNeverFollowed() {
        val target = root.resolve("elsewhere.desktop")
        val theirs = LinuxAutostartEntry.render(LAUNCHER, icon = null) + "# not ours to touch\n"
        Files.writeString(target, theirs)
        Files.createDirectories(directory)
        link(entry.file, target)

        assertEquals(State.FOREIGN, entry.state())
        assertEquals(State.FOREIGN, entry.disable())
        assertTrue(Files.isSymbolicLink(entry.file), "turning off must leave a link it did not write")

        assertEquals(State.ENABLED, entry.enable())
        assertFalse(Files.isSymbolicLink(entry.file))
        assertTrue(Files.isRegularFile(entry.file, LinkOption.NOFOLLOW_LINKS))
        assertEquals(theirs, Files.readString(target), "the file behind the link must not be written")

        assertEquals(State.ABSENT, entry.disable())
        assertEquals(theirs, Files.readString(target))
    }

    @Test
    fun aLinkThatPointsNowhereIsNotAbsent() {
        Files.createDirectories(directory)
        link(entry.file, root.resolve("gone.desktop"))

        assertEquals(State.FOREIGN, entry.state())
        assertEquals(State.ENABLED, entry.enable())
        assertFalse(Files.exists(root.resolve("gone.desktop"), LinkOption.NOFOLLOW_LINKS), "nothing may be created behind the link")
    }

    /** The autostart directory itself may be a link, as dotfile managers make it: that one is followed. */
    @Test
    fun aLinkedAutostartDirectoryIsUsed() {
        val real = Files.createDirectories(root.resolve("dotfiles").resolve("autostart"))
        Files.createDirectories(directory.parent)
        link(directory, real)

        assertEquals(State.ENABLED, entry.enable())
        assertEquals(listOf("app.tenshu.control.desktop"), names(real))
    }

    /** ⚠ A failed write must read as what is there, never as on, and leave no temporary file behind. */
    @Test
    fun aDirectoryAtThePathMakesTurningOnFail() {
        Files.createDirectories(entry.file.resolve("inside"))

        assertEquals(State.FOREIGN, entry.state())
        assertEquals(State.FOREIGN, entry.enable())
        assertEquals(State.FOREIGN, entry.disable())
        assertTrue(Files.isDirectory(entry.file.resolve("inside"), LinkOption.NOFOLLOW_LINKS))
        assertEquals(listOf("app.tenshu.control.desktop"), names(directory))
    }

    /** Anything this writes is a few hundred bytes. A file far larger is not read to find out. */
    @Test
    fun anOversizedFileIsNotOurs() {
        write(LinuxAutostartEntry.render(LAUNCHER, icon = null) + "#".repeat(70_000) + "\n")
        assertEquals(State.FOREIGN, entry.state())
    }

    @Test
    fun theEntryAndTheDirectoriesItCreatesAreOwnerOnly() {
        assumeTrue("needs a file system with POSIX permissions", "posix" in root.fileSystem.supportedFileAttributeViews())
        entry.enable()

        assertEquals("rw-------", permissions(entry.file))
        assertEquals("rwx------", permissions(directory))
        assertEquals("rwx------", permissions(directory.parent))
    }

    /**
     * GNOME's Startup Applications rewrites the file when it unticks the entry: every key kept, its
     * own key set to false, and the user's umask for the mode. Turning it on here is a fresh write.
     */
    @Test
    fun anEntryTheDesktopRewroteIsOffAndTurningItOnMakesItOwnerOnlyAgain() {
        assumeTrue("needs a file system with POSIX permissions", "posix" in root.fileSystem.supportedFileAttributeViews())
        entry.enable()
        val rewritten = Files.readString(entry.file).replace("X-GNOME-Autostart-enabled=true", "X-GNOME-Autostart-enabled=false")
        Files.writeString(entry.file, rewritten)
        Files.setPosixFilePermissions(entry.file, PosixFilePermissions.fromString("rw-rw-r--"))

        assertEquals(State.DISABLED, entry.state())
        assertEquals(State.ENABLED, entry.enable())
        assertEquals("rw-------", permissions(entry.file))
    }

    /** A directory that was already there keeps the permissions its owner gave it. */
    @Test
    fun anExistingDirectoryKeepsItsPermissions() {
        assumeTrue("needs a file system with POSIX permissions", "posix" in root.fileSystem.supportedFileAttributeViews())
        Files.createDirectories(directory)
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxr-xr-x"))
        entry.enable()

        assertEquals("rwxr-xr-x", permissions(directory))
        assertEquals("rw-------", permissions(entry.file))
    }

    @Test
    fun theDirectoryFollowsXdgConfigHome() {
        val home = "/home/me"
        assertEquals(Paths.get("/home/me/.config/autostart"), LinuxAutostartEntry.autostartDirectory(null, home))
        assertEquals(Paths.get("/data/config/autostart"), LinuxAutostartEntry.autostartDirectory("/data/config", home))
        // Empty or relative: the Base Directory specification says to ignore it.
        assertEquals(Paths.get("/home/me/.config/autostart"), LinuxAutostartEntry.autostartDirectory("", home))
        assertEquals(Paths.get("/home/me/.config/autostart"), LinuxAutostartEntry.autostartDirectory("config", home))
        assertNull(LinuxAutostartEntry.autostartDirectory(null, null))
        assertNull(LinuxAutostartEntry.autostartDirectory("relative", ""))
    }

    /** A relative `Exec` is looked up in the session's `PATH`, and a line break would end the key. */
    @Test
    fun aLauncherAnEntryCannotNameIsNotOffered() {
        assertNotNull(LinuxAutostartEntry.forLauncher(LAUNCHER, directory))
        assertNull(LinuxAutostartEntry.forLauncher("bin/TenshuControl", directory))
        assertNull(LinuxAutostartEntry.forLauncher("", directory))
        assertNull(LinuxAutostartEntry.forLauncher("/opt/tenshu\nExec=/bin/sh", directory))
        assertNull(LinuxAutostartEntry.forLauncher("/opt/tenshu\tcontrol", directory))
        assertNull(LinuxAutostartEntry.forLauncher(LAUNCHER, null))
    }

    /** An app image keeps its icon beside the launcher; the entry names it only when it is there. */
    @Test
    fun thePackagedIconIsNamedWhenTheAppImageHasOne() {
        val image = root.resolve("opt").resolve("tenshu").resolve("control")
        val launcher = Files.createDirectories(image.resolve("bin")).resolve("TenshuControl")
        Files.writeString(launcher, "")
        assumeTrue("needs absolute paths that start with a slash", launcher.toString().startsWith("/"))

        assertFalse(render(launcher).contains("Icon="))

        val icon = Files.createDirectories(image.resolve("lib")).resolve("TenshuControl.png")
        Files.writeString(icon, "")
        assertTrue(render(launcher).contains("\nIcon=$icon\n"))
    }

    // --- the switch over the entry -------------------------------------------------------------

    private val agents = Files.createDirectories(root.resolve("launch-agents")).toFile()

    @Test
    fun theSwitchFollowsWhatIsOnDisk() {
        val manager = manager()
        assertFalse(manager.isAutostartEnabled())
        assertTrue(manager.enable())
        assertTrue(manager.isAutostartEnabled())
        assertFalse(manager.isApprovalRequired())

        // Removed in the desktop's own Startup Applications, behind the switch's back.
        Files.delete(entry.file)
        assertFalse(manager.isAutostartEnabled())

        assertTrue(manager.enable())
        assertTrue(manager.disable())
        assertFalse(manager.isAutostartEnabled())
        assertEquals(State.ABSENT, entry.state())
        assertEquals(emptyList(), agents.list()?.toList().orEmpty(), "Linux must never write a LaunchAgent plist")
    }

    /** ⚠ On is what was written and read back, never what was asked for. */
    @Test
    fun aSwitchThatCouldNotWriteDoesNotClaimToBeOn() {
        Files.createDirectories(entry.file.resolve("inside"))
        val manager = manager()

        assertFalse(manager.enable())
        assertFalse(manager.isAutostartEnabled())
    }

    @Test
    fun anotherLaunchersEntryIsOffForThisSwitch() {
        entryFor("/usr/local/bin/other-control").enable()
        val manager = manager()

        assertFalse(manager.isAutostartEnabled())
        // Nothing starts this launcher, so "off" holds; the other entry is still there.
        assertTrue(manager.disable())
        assertEquals(State.FOREIGN, entry.state())
    }

    /** A developer run has no entry to manage: every call is inert and nothing is written. */
    @Test
    fun withoutAPackagedLauncherTheSwitchIsInert() {
        val manager = DesktopStartAtLoginManager(
            daemonExecutablePath = "/usr/lib/jvm/bin/java",
            daemonAgent = LaunchAgentManager.forDaemon(agents),
            trayAgent = LaunchAgentManager.forTray(agents),
            supported = false,
            windowsTask = null,
            linuxAutostart = entry,
        )

        assertFalse(manager.enable())
        assertFalse(manager.isAutostartEnabled())
        assertEquals(State.ABSENT, entry.state())
    }

    private fun manager() = DesktopStartAtLoginManager(
        daemonExecutablePath = LAUNCHER,
        daemonAgent = LaunchAgentManager.forDaemon(agents),
        trayAgent = LaunchAgentManager.forTray(agents),
        supported = true,
        windowsTask = null,
        linuxAutostart = entry,
    )

    private fun entryFor(launcher: String): LinuxAutostartEntry =
        assertNotNull(LinuxAutostartEntry.forLauncher(launcher, directory), "an entry for $launcher")

    private fun render(launcher: Path): String {
        val packaged = assertNotNull(LinuxAutostartEntry.forLauncher(launcher.toString(), directory))
        assertEquals(State.ENABLED, packaged.enable())
        return Files.readString(packaged.file)
    }

    private fun write(content: String) {
        Files.createDirectories(directory)
        Files.writeString(entry.file, content)
    }

    /** Skips the test where this user may not create links (Windows without the privilege). */
    private fun link(link: Path, target: Path) {
        val made = runCatching { Files.createSymbolicLink(link, target) }.isSuccess
        assumeTrue("needs a file system and a user that can create symbolic links", made)
    }

    private fun names(directory: Path): List<String> =
        Files.newDirectoryStream(directory).use { stream -> stream.map { it.fileName.toString() }.sorted() }

    private fun permissions(path: Path): String =
        PosixFilePermissions.toString(Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS))

    private companion object {
        const val LAUNCHER = "/opt/tenshu/control/bin/TenshuControl"
    }
}
