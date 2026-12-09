package app.tenshu.linux

import java.nio.file.Files
import java.nio.file.Path

/**
 * What the peer gate reads from a process's `/proc/<pid>` entry. An interface so a test can make one
 * read disagree with another, which a fixture tree of plain files cannot.
 *
 * Every answer is nullable, and `null` means "could not be read": the entry is gone, or it belongs to
 * a process this user may not inspect (another uid, or one that is not dumpable). The gate treats
 * that as a refusal, never as an empty answer.
 */
interface LinuxProcEntries {

    /** Where `/proc/<pid>/exe` points, as text. The kernel appends `" (deleted)"` to an unlinked file's path. */
    fun exe(pid: Int): Path?

    /**
     * A path that *opens* the running image of [pid], whatever [exe] says its name is. Following
     * `/proc/<pid>/exe` reaches the inode the process is executing, even after the file at that
     * name has been replaced.
     */
    fun runningImage(pid: Int): Path

    /**
     * The mount namespace [pid] runs in, as the kernel names it (`mnt:[4026531841]`). A launcher
     * resolves its loader, libraries, jars and runtime by path in **its** namespace, so the install
     * checks, which run in this one, say something about the peer only when the two are the same.
     */
    fun mountNamespace(pid: Int): String?

    /** The mount namespace of this process. */
    fun ownMountNamespace(): String?

    /** [pid]'s root directory as seen from here: `/` unless it was changed (`chroot`, `pivot_root`). */
    fun rootDirectory(pid: Int): Path?

    /**
     * [pid]'s environment region as it reads **now**. The kernel shows the memory the process was
     * started with, and the process can overwrite that memory, so this is what a process that is not
     * hiding anything was started with, and no more than that.
     */
    fun environment(pid: Int): LinuxEnvironment?

    /** The pid tracing [pid] (`TracerPid` in `status`); `0` when nothing is. */
    fun tracerPid(pid: Int): Int?

    /** [pid]'s start time in clock ticks since boot and whether it is still running (`stat`). */
    fun startOf(pid: Int): ProcessStart?

    data class ProcessStart(val startTicks: Long, val running: Boolean)
}

/**
 * A process's environment as the gate needs it: every variable's name, and the values of the few
 * whose value decides ([VALUE_JUDGED]).
 *
 * ⚠ No other value leaves the reader. An environment holds tokens and passwords, and what the gate
 * reads ends up in a log line.
 */
data class LinuxEnvironment(
    val names: Set<String>,
    /** Each occurrence's value, in the order the environment holds them. */
    val judgedValues: Map<String, List<String>> = emptyMap(),
) {
    companion object {
        /**
         * The variables a stock desktop session sets for every process, so that their mere presence
         * cannot be a refusal: Ubuntu exports `GTK_MODULES=gail:atk-bridge` from
         * `/etc/X11/Xsession.d/90atk-adaptor`.
         */
        val VALUE_JUDGED: Set<String> = setOf("GTK_MODULES", "GTK3_MODULES")
    }
}

/** [LinuxProcEntries] over a real `/proc`, or over a fixture tree shaped like one. */
class LinuxProc(private val root: Path = Path.of("/proc")) : LinuxProcEntries {

    override fun exe(pid: Int): Path? = runCatching { Files.readSymbolicLink(runningImage(pid)) }.getOrNull()

    override fun runningImage(pid: Int): Path = root.resolve("$pid/exe")

    override fun mountNamespace(pid: Int): String? = mountNamespaceOf(pid.toString())

    override fun ownMountNamespace(): String? = mountNamespaceOf("self")

    private fun mountNamespaceOf(entry: String): String? =
        runCatching { Files.readSymbolicLink(root.resolve("$entry/ns/mnt")).toString() }.getOrNull()

    override fun rootDirectory(pid: Int): Path? =
        runCatching { Files.readSymbolicLink(root.resolve("$pid/root")) }.getOrNull()

    override fun environment(pid: Int): LinuxEnvironment? = runCatching {
        val file = root.resolve("$pid/environ")
        // Bounded: this runs for every connection, on a file whose size the peer chose.
        Files.newInputStream(file).use { input ->
            val bytes = input.readNBytes(MAX_ENVIRON_BYTES + 1)
            if (bytes.size > MAX_ENVIRON_BYTES) return@runCatching null
            // NUL-separated `NAME=value` entries. Latin-1 keeps every byte, so no name is mangled.
            val entries = String(bytes, Charsets.ISO_8859_1).split('\u0000').filter { it.isNotEmpty() }
            LinuxEnvironment(
                names = entries.mapTo(LinkedHashSet()) { it.substringBefore('=') },
                // ⚠ Every occurrence, in order: an environment may hold a name twice, and the C
                // library answers with the first while a map would keep the last.
                judgedValues = entries
                    .filter { it.substringBefore('=') in LinuxEnvironment.VALUE_JUDGED }
                    .groupBy({ it.substringBefore('=') }, { it.substringAfter('=', "") }),
            )
        }
    }.getOrNull()

    override fun tracerPid(pid: Int): Int? = runCatching {
        Files.readAllLines(root.resolve("$pid/status"), Charsets.ISO_8859_1)
            .firstOrNull { it.startsWith("TracerPid:") }
            ?.substringAfter(':')?.trim()?.toIntOrNull()
    }.getOrNull()

    override fun startOf(pid: Int): LinuxProcEntries.ProcessStart? = runCatching {
        val stat = String(Files.readAllBytes(root.resolve("$pid/stat")), Charsets.ISO_8859_1)
        // `pid (comm) state ppid …`. The command name may itself hold spaces and brackets, so the
        // fields are counted from the LAST closing bracket: state is the 1st after it, starttime
        // (field 22 of the line) the 20th.
        val fields = stat.substringAfterLast(')').trim().split(' ')
        val state = fields.getOrNull(0)?.singleOrNull() ?: return@runCatching null
        val start = fields.getOrNull(19)?.toLongOrNull() ?: return@runCatching null
        LinuxProcEntries.ProcessStart(startTicks = start, running = state != 'Z' && state != 'X')
    }.getOrNull()

    private companion object {
        /** Far above any real session's environment, far below what would hurt the accept path. */
        const val MAX_ENVIRON_BYTES = 1 shl 20
    }
}

/**
 * The pin for a kernel without `SO_PEERPIDFD` (before Linux 6.5): the pid together with the start time
 * of the process that holds it now. A recycled pid belongs to a process that started later, so an
 * unchanged start time after the reads means they described one process.
 *
 * ⚠ Weaker than a pidfd, which is why it is only the fallback: the first read happens after the
 * connection was accepted, so a peer that exited before it, with its pid already reused, is pinned as
 * the newcomer. The pidfd refers to the process that connected and has no such gap.
 */
internal class StartTimePin private constructor(
    private val proc: LinuxProcEntries,
    private val pid: Int,
    private val startTicks: Long,
) : LinuxPeerPin {

    override val kind: LinuxPeerPin.Kind get() = LinuxPeerPin.Kind.START_TIME

    override fun stillHolds(): Boolean {
        val now = proc.startOf(pid) ?: return false
        return now.running && now.startTicks == startTicks
    }

    override fun close() = Unit

    companion object {
        /** `null` when [pid] has no readable entry or is no longer running. */
        fun take(proc: LinuxProcEntries, pid: Int): StartTimePin? {
            val start = proc.startOf(pid)?.takeIf { it.running } ?: return null
            return StartTimePin(proc, pid, start.startTicks)
        }
    }
}
