package app.tenshu.control.bridge

/**
 * The Linux mount's deletes that are answered and hidden but not carried out yet
 * (`desktop-linux-file-manager.md` §3.6): path to whether it is a folder, in the order they were asked for. Pure, so
 * the rules are tested without a mount.
 *
 * ⚠⚠ A held delete names a PATH, and a path can be taken by something else before the delete is carried out: a
 * folder removed and replaced (`rm -rf d && mv d.new d`). So whenever a folder leaves its path whole, everything held
 * under it goes with it ([takeAt], [forgetUnder]); left behind, those deletes would later be carried out against the
 * same-named files of whatever took the path.
 */
internal class LinuxDriveHeldDeletes {
    private val held = LinkedHashMap<String, Boolean>()

    @get:Synchronized
    val isEmpty: Boolean get() = held.isEmpty()

    @Synchronized
    fun hold(path: String, isFolder: Boolean) {
        held[path] = isFolder
    }

    /**
     * Every held delete to carry out, and nothing held after: a folder stands for everything held under it, since it
     * moves whole.
     */
    @Synchronized
    fun takeAll(): List<Pair<String, Boolean>> {
        val all = held.toList()
        held.clear()
        return all.filter { (path, _) -> all.none { (other, _) -> other != path && path.startsWith("$other/") } }
    }

    /**
     * The delete held at exactly [path], to carry out now because something new is about to take the path: whether it
     * is a folder, or null when none is held. With a folder goes everything held under it.
     */
    @Synchronized
    fun takeAt(path: String): Boolean? {
        val isFolder = held.remove(path) ?: return null
        if (isFolder) forgetUnder(path)
        return isFolder
    }

    /** The folder at [path] left its path whole (to the Trash): what was held under it went with it. */
    @Synchronized
    fun forgetUnder(path: String) {
        held.keys.removeAll { it.startsWith("$path/") }
    }

    /** A delete held at or under a folder that moves is carried out where the folder went. */
    @Synchronized
    fun move(from: String, to: String) {
        val moved = held.entries.mapNotNull { (path, isFolder) -> LinuxDriveWrites.moved(path, from, to)?.let { Triple(path, it, isFolder) } }
        for ((path, _, _) in moved) held.remove(path)
        for ((_, now, isFolder) in moved) held[now] = isFolder
    }
}
