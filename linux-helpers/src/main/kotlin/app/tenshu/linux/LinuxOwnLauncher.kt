package app.tenshu.linux

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/**
 * Whether the launcher this process was started from is still the file at its install path
 * (`docs/proposals/desktop-linux-port.md` §13.2).
 *
 * A package upgrade renames a new launcher over the old one. The running process keeps executing the
 * old file, which the kernel then reports as `<path> (deleted)`, and from that moment the peer gate
 * of every app started from the new files refuses it ([LinuxInstallLayout.resolve]). Nothing but a
 * restart ends that, so a process has to notice it itself.
 *
 * ⚠ It reads this process's own `/proc` entry and decides nothing about trust: the answer is where to
 * find the successor of a process that already runs, not whether a peer may connect.
 */
class LinuxOwnLauncher(
    private val proc: LinuxProcEntries = LinuxProc(),
    private val pid: Int = ProcessHandle.current().pid().toInt(),
    private val installRoot: Path = LinuxInstallLayout.DEFAULT_INSTALL_ROOT,
) {

    sealed interface State {
        /** Not started from the install root (a developer run), or the entry could not be read. */
        data object NotInstalled : State

        /** The running image is the file at the install path. */
        data object Current : State

        /**
         * Another file is at the install path now.
         *
         * @param identity changes whenever the file at [launcher] does, so a caller can wait for an
         *   upgrade that is still writing to finish.
         */
        data class Replaced(val launcher: Path, val identity: String) : State

        /** Nothing is at the install path: the package was removed, or is being unpacked. */
        data object Removed : State
    }

    fun state(): State {
        val exe = proc.exe(pid) ?: return State.NotInstalled
        val text = exe.toString()
        val unlinked = text.endsWith(DELETED_SUFFIX)
        val launcher = if (unlinked) Path.of(text.removeSuffix(DELETED_SUFFIX)) else exe
        if (!launcher.isAbsolute || !launcher.startsWith(installRoot)) return State.NotInstalled

        if (!unlinked && runCatching { Files.isSameFile(proc.runningImage(pid), launcher) }.getOrDefault(false)) {
            return State.Current
        }
        val attributes = runCatching {
            Files.readAttributes(launcher, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }.getOrNull()
        if (attributes == null || !attributes.isRegularFile) return State.Removed
        return State.Replaced(launcher, "${attributes.fileKey()}@${attributes.lastModifiedTime().toMillis()}:${attributes.size()}")
    }

    private companion object {
        /** What the kernel appends to the path of an unlinked file in `/proc/<pid>/exe`. */
        const val DELETED_SUFFIX = " (deleted)"
    }
}
