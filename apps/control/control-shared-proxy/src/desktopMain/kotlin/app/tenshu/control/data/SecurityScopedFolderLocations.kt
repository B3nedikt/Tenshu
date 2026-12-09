package app.tenshu.control.data

import org.tenshu.core.ingest.TenshuDriveLocation
import org.tenshu.core.ingest.containsOnThisMachine
import java.nio.file.Files
import java.nio.file.Path

/** Where the macOS backup-folder picker starts, and the one place it must never accept. */
object SecurityScopedFolderLocations {
    private val SANDBOX_CONTAINER_HOME = Regex("^(.+)/Library/Containers/[^/]+/Data/?$")

    /**
     * The user's Pictures folder. ⚠ Under the App Sandbox `user.home` is Control's container, whose
     * `Pictures` is not the folder the user knows, so the container suffix is removed first.
     */
    fun picturesDirectory(userHome: String): String {
        val home = SANDBOX_CONTAINER_HOME.find(userHome)?.groupValues?.get(1) ?: userHome.trimEnd('/')
        return "$home/Pictures"
    }

    /**
     * Whether [path] is Tenshu Drive's own folder (the macOS File Provider mount, or this machine's
     * Windows sync root) or inside it. Backing that up would upload the realm into itself. The path
     * is also checked resolved, so a symlink cannot hide it.
     */
    fun isOwnDriveLocation(path: String): Boolean {
        if (TenshuDriveLocation.containsOnThisMachine(path)) return true
        val resolved = runCatching { resolveThroughLinks(Path.of(path).toAbsolutePath()) }.getOrNull() ?: return false
        return TenshuDriveLocation.containsOnThisMachine(resolved.toString())
    }

    /**
     * [path] with its links resolved, even when its last parts do not exist yet: the deepest existing
     * ancestor is resolved and the rest appended. ⚠ `toRealPath` alone throws for a missing path, and
     * `canonicalPath` does not resolve links on Windows.
     */
    private fun resolveThroughLinks(path: Path): Path {
        var existing: Path = path
        while (!Files.exists(existing)) existing = existing.parent ?: return path
        return existing.toRealPath().resolve(existing.relativize(path))
    }
}
