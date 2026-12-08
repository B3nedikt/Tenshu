package app.tenshu.linux

import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions

/**
 * A tree shaped like a machine with one Tenshu app installed and one process running from it:
 *
 * ```
 * <base>/opt/tenshu/drive/bin/TenshuDrive               the launcher
 * <base>/proc/4242/{exe,environ,status,stat,ns/mnt}     its /proc entry
 * <base>/proc/self/ns/mnt                               this process's own namespace
 * ```
 *
 * The test owns every file, so the "trusted owner" is the test's own uid and the ownership walk
 * starts at `<base>` rather than at a world-writable `/tmp`. Modes are set explicitly: the process
 * umask must not decide whether a test passes.
 *
 * ⚠⚠⚠ **Nothing in this tree may link to a directory outside it, and [close] must never follow a
 * link.** A fixture that modelled `/proc/<pid>/root` as a real link to `/` and was removed with
 * `File.deleteRecursively()`, which follows links into directories, deleted the filesystem of the
 * machine its test ran on. So the peer's root directory is a value ([rootDirectory]) served by
 * [proc], never a link on disk, and [close] walks without following links. `InstallFixtureTest`
 * pins the second half.
 */
internal class InstallFixture(val pid: Int = 4242) : AutoCloseable {

    val base: Path = Files.createTempDirectory(PREFIX).toRealPath()
    val installRoot: Path = dir(base.resolve("opt/tenshu"))
    val appDir: Path = dir(installRoot.resolve("drive"))
    val binDir: Path = dir(appDir.resolve("bin"))
    val launcher: Path = file(binDir.resolve("TenshuDrive"), "#!launcher")
    val procRoot: Path = dir(base.resolve("proc"))
    val procEntry: Path = dir(procRoot.resolve(pid.toString()))

    val ownUid: Int = Files.getAttribute(base, "unix:uid") as Int

    /** What [proc] answers for the peer's root directory; `null` reads as "could not be read". */
    var rootDirectory: String? = "/"

    init {
        chmod(base, "rwxr-xr-x")
        chmod(base.resolve("opt"), "rwxr-xr-x")
        Files.createSymbolicLink(procEntry.resolve("exe"), launcher)
        mountNamespace(of = pid.toString(), name = MOUNT_NAMESPACE)
        mountNamespace(of = "self", name = MOUNT_NAMESPACE)
        // What a stock Ubuntu session hands every desktop process, GTK_MODULES included.
        environ("HOME=/home/u", "PATH=/usr/bin", "XDG_RUNTIME_DIR=/run/user/1000", "GTK_MODULES=gail:atk-bridge")
        status(tracerPid = 0)
        stat(startTicks = 5_000, state = 'S')
    }

    fun layout(trustedOwnerUid: Int = ownUid): LinuxInstallLayout =
        LinuxInstallLayout(installRoot = installRoot, trustedOwnerUid = trustedOwnerUid, checkedFrom = base)

    /** The fixture's `/proc`, read by the real [LinuxProc] except for the root directory (see the class note). */
    fun proc(): LinuxProcEntries {
        val files = LinuxProc(procRoot)
        return object : LinuxProcEntries by files {
            override fun rootDirectory(pid: Int): Path? = this@InstallFixture.rootDirectory?.let { Path.of(it) }
        }
    }

    /**
     * `<proc>/<of>/ns/mnt`, which the kernel presents as a link whose text names the namespace. The
     * text is not a path to anything, so the link dangles.
     */
    fun mountNamespace(of: String, name: String?) {
        val link = Files.createDirectories(procRoot.resolve("$of/ns")).resolve("mnt")
        Files.deleteIfExists(link)
        if (name != null) Files.createSymbolicLink(link, Path.of(name))
    }

    fun environ(vararg entries: String) {
        Files.write(procEntry.resolve("environ"), entries.joinToString("") { "$it\u0000" }.toByteArray(Charsets.ISO_8859_1))
    }

    fun status(tracerPid: Int) {
        Files.writeString(
            procEntry.resolve("status"),
            "Name:\tTenshuDrive\nUmask:\t0002\nState:\tS (sleeping)\nPid:\t$pid\nPPid:\t1\nTracerPid:\t$tracerPid\nUid:\t1000\t1000\t1000\t1000\n",
        )
    }

    /** A `stat` line with the fields the kernel writes, [startTicks] in the 22nd. */
    fun stat(startTicks: Long, state: Char, comm: String = "TenshuDrive") {
        val afterComm = listOf(state.toString(), "1", "$pid", "$pid", "0", "-1", "4194304", "100", "0", "0", "0", "5", "3", "0", "0", "20", "0", "30", "0", "$startTicks", "1000000", "500")
        Files.writeString(procEntry.resolve("stat"), "$pid ($comm) ${afterComm.joinToString(" ")}\n")
    }

    fun chmod(path: Path, permissions: String) {
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions))
    }

    private fun dir(path: Path): Path = Files.createDirectories(path).also { chmod(it, "rwxr-xr-x") }

    fun file(path: Path, content: String): Path = Files.writeString(path, content).also { chmod(it, "rwxr-xr-x") }

    override fun close() {
        deleteTreeWithoutFollowingLinks(base)
    }

    companion object {
        const val MOUNT_NAMESPACE = "mnt:[4026531841]"

        private const val PREFIX = "tenshu-linux-fixture"

        /** POSIX owners and modes, which the layout rules are written in. Absent on Windows. */
        val supported: Boolean = "unix" in FileSystems.getDefault().supportedFileAttributeViews()

        /**
         * Removes [root] and what is in it. `Files.walkFileTree` without `FOLLOW_LINKS` hands a
         * symbolic link to `visitFile`, so the link is removed and its target is never entered.
         *
         * ⚠⚠⚠ Never replace this with `File.deleteRecursively()`: that follows a link to a directory
         * and deletes what it finds there.
         */
        fun deleteTreeWithoutFollowingLinks(root: Path) {
            check(root.fileName.toString().startsWith(PREFIX)) { "refusing to delete $root: not a fixture directory" }
            Files.walkFileTree(
                root,
                object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        Files.deleteIfExists(file)
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = FileVisitResult.CONTINUE

                    override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                        Files.deleteIfExists(dir)
                        return FileVisitResult.CONTINUE
                    }
                },
            )
        }
    }
}
