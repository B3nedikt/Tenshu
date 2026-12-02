package app.tenshu.control.data

import org.tenshu.core.ingest.TenshuDriveLocation
import java.io.File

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
     * Whether [path] is Tenshu Drive's own File Provider mount or inside it. Backing that up would
     * upload the realm into itself. The path is also checked resolved, so a symlink cannot hide it.
     */
    fun isOwnDriveLocation(path: String): Boolean {
        if (TenshuDriveLocation.contains(path)) return true
        val resolved = runCatching { File(path).canonicalPath }.getOrNull() ?: return false
        return TenshuDriveLocation.contains(resolved)
    }
}
