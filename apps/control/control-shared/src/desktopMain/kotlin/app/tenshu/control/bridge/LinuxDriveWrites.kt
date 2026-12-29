package app.tenshu.control.bridge

import app.tenshu.linux.FuseErrno
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/**
 * The Linux mount's write rules that need no mount (`desktop-linux-file-manager.md` §3.6, F3): pure, so they are
 * tested without FUSE. The conflict naming and the Trash path are Windows', reused as they are.
 */
internal object LinuxDriveWrites {

    /**
     * A name editors and browsers use for a file on its way to somewhere else: kept in staging and never uploaded unless
     * it is renamed to a real name. Windows' list (§7.10) plus what Linux programs leave: GLib's `.goutputstream-*`,
     * Vim's swap files and `*~` backups, Emacs' `.#*` locks, LibreOffice's `.~lock.*#`.
     */
    fun isTemporary(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        if (lower.startsWith(".goutputstream-") || lower.startsWith(".#") || lower.endsWith("~")) return true
        if (lower.startsWith("~$") || lower.startsWith(".~lock.") || lower.startsWith("~wr")) return true
        if (Regex("""\.sw[a-p]$""").containsMatchIn(lower) && lower.startsWith(".")) return true
        return TEMPORARY_SUFFIXES.any { lower.endsWith(it) }
    }

    /**
     * Whether a write refused with this bridge code ([writeFailureCode]) stays refused however often it is asked
     * again: the plan is full, or the folder to write into is not there. Everything else is tried again by the clock.
     */
    fun isLastingRefusal(code: String): Boolean = code == "over_quota" || code == "not_found"

    /** The errno a refused write is answered with: "no space" for the plan, as a full disk is. */
    fun errnoOf(code: String): Int = when (code) {
        "already_exists" -> FuseErrno.EEXIST
        "not_found" -> FuseErrno.ENOENT
        "over_quota" -> FuseErrno.ENOSPC
        else -> FuseErrno.EIO
    }

    private val TEMPORARY_SUFFIXES = listOf(".tmp", ".temp", ".crdownload", ".partial", ".part", ".download")

    /**
     * A folder that is never made at the top of the mount: the freedesktop trash's `.Trash` and `.Trash-<uid>`.
     * Refused, the file manager offers to delete for good, which becomes a move to the realm's `/Trash` (§5.4).
     */
    fun isRefusedTopFolder(name: String): Boolean = name == ".Trash" || Regex("""\.Trash-[0-9]+""").matches(name)

    /**
     * The largest file the mount takes: the file-service uploads one `ByteArray` (2 GiB at most), and Control holds it
     * whole in its heap while it does, so a third of the heap where that is less. A write past it fails with `EFBIG`
     * rather than at `close`, which programs ignore (§3.6).
     */
    fun writeLimit(maxHeap: Long = Runtime.getRuntime().maxMemory()): Long = minOf(Int.MAX_VALUE.toLong() - 64, maxHeap / 3)

    /** What a conflict copy is named after: the machine's host name. */
    fun computerName(): String =
        runCatching { Files.readString(Path.of("/proc/sys/kernel/hostname")).trim() }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: "this computer"

    /** `/a/b` for [name] in the folder at [parent] (`""` is the root). */
    fun childPath(parent: String, name: String): String = "${parent.trimEnd('/')}/$name"

    /** [path] with [from] (itself, or a folder above it) replaced by [to]; null when [from] is neither. */
    fun moved(path: String, from: String, to: String): String? = when {
        path == from -> to
        path.startsWith("$from/") -> to + path.substring(from.length)
        else -> null
    }
}
