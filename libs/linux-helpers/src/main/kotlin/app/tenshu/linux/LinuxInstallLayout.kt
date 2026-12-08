package app.tenshu.linux

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * Decides whether a running image is the launcher of an app installed under the Tenshu install
 * root, in a place only an administrator can change (`docs/proposals/desktop-linux-port.md` §3.1
 * step 3, §4.1).
 *
 * Linux has no code signature to check, so the identity of a peer is **where its binary lives**. That
 * means something only because the location is root-owned: a `.deb` installs
 * `/opt/tenshu/<app>/bin/<launcher>` as root, and the same user who runs an impostor cannot write
 * there.
 *
 * The launcher must be exactly `<installRoot>/<app>/bin/<name>`:
 *  - ⚠⚠ **`bin/` and nothing deeper.** A Java runtime that carries a `java` command is a root-owned
 *    file too, and one that runs whatever jar it is handed. "Somewhere under the install root" would
 *    admit it. The runtime the packages share is at `<installRoot>/runtime`, which has the shape of
 *    an app's directory: it must have no `bin/` (the packaging refuses one), and `runtime` is no
 *    app's name, so the caller's policy refuses it even if it had.
 *  - Every directory from [checkedFrom] down to `bin`, and the launcher itself, is owned by
 *    [trustedOwnerUid], is not writable by group or others, and is not a symbolic link.
 *  - The running image **is** that file ([resolve]'s `runningImage`), not merely something that
 *    reports its name.
 *
 * ⚠ The app's jars, its `.cfg` and its runtime are not inspected. They sit below [installRoot], which
 * the walk has shown only root can alter, and the package that put them there owns their modes.
 * ⚠⚠ Below the install root, not below `<app>`: the packages keep one runtime and one copy of the
 * files every app carries in `<installRoot>/runtime` and `<installRoot>/common`, and each launcher
 * loads from there (`scripts/linux_share_files.py`). Neither directory is an app. They have no
 * `bin/`, and no catalogue names them, so nothing in them is ever a peer.
 * ⚠⚠ That holds in the mount namespace this code runs in. The peer resolves those files in its own,
 * which is why [LinuxPeerDecision] also requires the peer to share this namespace and this root.
 *
 * ⚠ Any regular file directly in `bin/` counts as a launcher of the app. A package must put nothing
 * else there; the launcher's name can be pinned per app once a `.deb` fixes it.
 *
 * The defaults are the production values. [trustedOwnerUid] and [checkedFrom] exist so the rules
 * can be tested on a tree an unprivileged test owns, below a `/tmp` that is world-writable.
 */
class LinuxInstallLayout(
    val installRoot: Path = DEFAULT_INSTALL_ROOT,
    private val trustedOwnerUid: Int = 0,
    private val checkedFrom: Path = installRoot.root ?: installRoot,
) {

    init {
        // Rooted, not `isAbsolute`: on Linux the two agree, but on Windows `/opt/tenshu` is `\opt\tenshu`,
        // rooted without a drive, and the tests that build every OS's peer gate run there too.
        require(installRoot.root != null && installRoot == installRoot.normalize()) { "installRoot must be rooted and normal: $installRoot" }
        require(installRoot.startsWith(checkedFrom)) { "checkedFrom ($checkedFrom) must be an ancestor of $installRoot" }
    }

    sealed interface Result {
        /** [launcher] is the launcher of the app installed in `<installRoot>/`[app]. */
        data class Launcher(val app: String, val launcher: Path) : Result

        /** [reason] is for the log, never for a decision. */
        data class Refused(val reason: String) : Result
    }

    /**
     * @param exe where `/proc/<pid>/exe` points, as text.
     * @param runningImage a path that opens the image the process is executing (`/proc/<pid>/exe` itself).
     */
    fun resolve(exe: Path, runningImage: Path): Result {
        if (!exe.isAbsolute || exe != exe.normalize()) return Result.Refused("'$exe' is not an absolute, normal path")
        if (!exe.startsWith(installRoot)) return Result.Refused("'$exe' is not under $installRoot")
        val relative = installRoot.relativize(exe)
        if (relative.nameCount != 3 || relative.getName(1).toString() != LAUNCHER_DIRECTORY) {
            return Result.Refused("'$exe' is not a launcher: expected $installRoot/<app>/$LAUNCHER_DIRECTORY/<name>")
        }
        if (exe.fileName.toString().endsWith(DELETED_SUFFIX)) {
            return Result.Refused("'$exe': the launcher was replaced or removed after it started (an upgrade?); restart the app")
        }

        var directory: Path? = exe.parent
        val directories = ArrayDeque<Path>()
        while (directory != null && directory.startsWith(checkedFrom)) {
            directories.addFirst(directory)
            directory = directory.parent
        }
        for (each in directories) {
            refusalFor(each, wantDirectory = true)?.let { return Result.Refused(it) }
        }
        refusalFor(exe, wantDirectory = false)?.let { return Result.Refused(it) }

        val same = runCatching { Files.isSameFile(runningImage, exe) }.getOrDefault(false)
        if (!same) return Result.Refused("the running image is not the file at '$exe' (replaced since it started?)")

        return Result.Launcher(app = relative.getName(0).toString(), launcher = exe)
    }

    /** Why [path] cannot be trusted, or `null` when only [trustedOwnerUid] can change it. */
    private fun refusalFor(path: Path, wantDirectory: Boolean): String? {
        val attributes = runCatching {
            Files.readAttributes(path, "unix:uid,mode,isRegularFile,isSymbolicLink", LinkOption.NOFOLLOW_LINKS)
        }.getOrElse { return "'$path' cannot be inspected (${it::class.simpleName})" }
        // A link is refused whatever it points at: its target can be re-pointed by whoever owns the link's
        // directory, and the text of the path would still look installed.
        if (attributes["isSymbolicLink"] == true) return "'$path' is a symbolic link"
        // A directory on the way needs no such test: something that is not one has nothing below it.
        if (!wantDirectory && attributes["isRegularFile"] != true) return "'$path' is not a regular file"
        val owner = attributes["uid"] as? Int ?: return "'$path' has no readable owner"
        if (owner != trustedOwnerUid) return "'$path' is owned by uid $owner, not by uid $trustedOwnerUid"
        val mode = attributes["mode"] as? Int ?: return "'$path' has no readable mode"
        if (mode and GROUP_OR_OTHER_WRITABLE != 0) {
            return "'$path' is writable by group or others (mode ${(mode and 0xFFF).toString(8)})"
        }
        return null
    }

    companion object {
        /** D4: the per-machine, root-owned install location every Tenshu `.deb` uses. */
        val DEFAULT_INSTALL_ROOT: Path = Path.of("/opt/tenshu")

        /** The directory of an app that holds its launchers, and only launchers. */
        const val LAUNCHER_DIRECTORY = "bin"

        private const val GROUP_OR_OTHER_WRITABLE = 0x12 // 0o022
        private const val DELETED_SUFFIX = " (deleted)"
    }
}
