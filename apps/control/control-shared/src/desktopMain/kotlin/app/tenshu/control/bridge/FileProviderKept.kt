package app.tenshu.control.bridge

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The items Finder's *Keep Downloaded* was chosen for on this Mac
 * (docs/proposals/desktop-macos-integration.md §5c).
 *
 * Holds **identifiers** ([FileProviderIds]), so a kept item stays kept through a rename or a move
 * made in Finder, and through every new version of its content. A folder keeps everything under
 * it: [stateOf] answers [KEPT_SELF] for a chosen item and [KEPT_BY_FOLDER] for what one covers.
 *
 * Only the choice lives here. The bytes are the system's: the extension answers a kept item with
 * the "download eagerly and keep" content policy, and Finder's own replica does the rest.
 *
 * ⚠ **Device-local, like the identifiers it holds**, and lost with them: a move made on another
 * device arrives as delete + create under a new identifier, so the item is no longer kept here.
 *
 * Not thread-safe; callers hold [FileProviderBridgeState.exclusive].
 */
internal class FileProviderKept(private val file: File? = null) {

    private val kept: MutableSet<String> = runCatching { file?.takeIf { it.isFile }?.readLines() }
        .getOrNull().orEmpty().filterTo(LinkedHashSet()) { it.isNotEmpty() }

    /** [KEPT_SELF], [KEPT_BY_FOLDER], or `null` for an item nothing keeps. */
    fun stateOf(path: String, ids: FileProviderIds): String? {
        if (kept.isEmpty()) return null
        var current = FileProviderIds.normalise(path)
        var state = KEPT_SELF
        while (current != FileProviderIds.ROOT_PATH) {
            if (ids.idAt(current) in kept) return state
            current = current.substringBeforeLast('/').ifEmpty { FileProviderIds.ROOT_PATH }
            state = KEPT_BY_FOLDER
        }
        return null
    }

    /** Keeps the item [id] names. A no-op under a kept folder; choices under it are now covered and dropped. */
    fun keep(id: String, ids: FileProviderIds) {
        val path = ids.pathFor(id) ?: return
        if (stateOf(path, ids) != null) return
        kept.removeAll { other -> ids.pathFor(other)?.startsWith("$path/") == true }
        kept += id
        save()
    }

    /** Stops keeping [id] and everything chosen under it. A kept folder above it still covers it. */
    fun release(id: String, ids: FileProviderIds) {
        val path = ids.pathFor(id) ?: return
        val gone = kept.removeAll { other ->
            other == id || ids.pathFor(other)?.startsWith("$path/") == true
        }
        if (gone) save()
    }

    /** Forgets every choice whose identifier names nothing any more. */
    fun prune(ids: FileProviderIds) {
        if (kept.removeAll { ids.pathFor(it) == null }) save()
    }

    private fun save() {
        val target = file ?: return
        runCatching {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, target.name + ".tmp")
            tmp.writeText(kept.joinToString("") { "$it\n" })
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }

    companion object {
        const val KEPT_SELF = "self"
        const val KEPT_BY_FOLDER = "folder"
    }
}
