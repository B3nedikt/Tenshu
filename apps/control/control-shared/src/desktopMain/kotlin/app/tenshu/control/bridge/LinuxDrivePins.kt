package app.tenshu.control.bridge

/**
 * The paths kept on this device (`desktop-linux-file-manager.md` §3.5, F4): *Keep on this device* adds one, *Free up
 * space* takes it and everything under it away. A file is kept when its path or a folder above it is.
 *
 * Paths, not content: an edit or a sync gives a file new content, and it must stay kept. A rename through the mount
 * carries them ([move]); a rename on another device does not, and the pin stays at the old path, kept for nothing until
 * something is there again.
 *
 * Not thread-safe; the mount guards it.
 */
internal class LinuxDrivePins(initial: Collection<String> = emptyList()) {
    private val paths = sortedSetOf<String>().apply { addAll(initial.map(::normal)) }

    val all: Set<String> get() = paths.toSet()

    /** [path] is kept, by itself or by a folder above it. */
    fun isKept(path: String): Boolean = keeper(path) != null

    /** The pinned path that keeps [path]: itself, the nearest folder above it, or null. */
    fun keeper(path: String): String? {
        var p = normal(path)
        while (true) {
            if (p in paths) return p
            if (p == "/") return null
            p = p.substringBeforeLast('/').ifEmpty { "/" }
        }
    }

    /** Pins [path], and drops pins under it, which it now covers. Answers whether anything changed. */
    fun pin(path: String): Boolean {
        val p = normal(path)
        if (isKept(p)) return false
        paths.removeAll { isUnder(it, p) }
        paths.add(p)
        return true
    }

    /** Unpins [path] and everything under it. A folder above it that is pinned stays so. */
    fun unpin(path: String): Boolean {
        val p = normal(path)
        return paths.removeAll { isUnder(it, p) }
    }

    /** [path] is [folder] or under it; everything is under the root. */
    private fun isUnder(path: String, folder: String) = folder == "/" || path == folder || path.startsWith("$folder/")

    /** A rename through the mount: pins at and under [from] follow it to [to]. */
    fun move(from: String, to: String) {
        val f = normal(from)
        val t = normal(to)
        val moved = paths.filter { LinuxDriveWrites.moved(it, f, t) != null }
        if (moved.isEmpty()) return
        paths.removeAll(moved.toSet())
        for (old in moved) paths.add(LinuxDriveWrites.moved(old, f, t)!!)
    }

    private fun normal(path: String): String = "/" + path.trim('/')
}
