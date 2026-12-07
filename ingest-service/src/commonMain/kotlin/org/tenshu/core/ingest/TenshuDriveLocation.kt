package org.tenshu.core.ingest

/**
 * Tenshu Drive's own folder on this machine: the macOS File Provider mount
 * (`~/Library/CloudStorage/TenshuDrive…`) or the Windows Cloud Files sync root
 * (`%USERPROFILE%\Tenshu Drive`, `ExplorerSyncRoot.defaultRoot`). Its contents are already in the
 * realm, so neither backup nor folder upload may read from it. Takes a path as given: a caller
 * holding a real file also checks the resolved path, so a symlink cannot hide the mount.
 *
 * ⚠ The Windows root is passed in rather than guessed from a `C:\Users\<name>` layout: a profile can
 * live anywhere (`D:\Profiles\alice`), and the sync root is built from the real one. JVM callers use
 * `containsOnThisMachine`, which supplies it. Either separator is accepted, because a desktop JVM on
 * Windows hands over `\`-separated paths.
 */
object TenshuDriveLocation {
    /** The sync root's folder name under the profile; must equal `ExplorerSyncRoot.DISPLAY_NAME`. */
    const val WINDOWS_FOLDER_NAME = "Tenshu Drive"

    private val MAC_MOUNT =
        Regex("""(^|[/\\])Library[/\\]CloudStorage[/\\]TenshuDrive(-[^/\\]*)?([/\\]|$)""", RegexOption.IGNORE_CASE)

    fun contains(path: String, windowsSyncRoot: String? = null): Boolean =
        MAC_MOUNT.containsMatchIn(path) || (windowsSyncRoot != null && isWithin(path, windowsSyncRoot))

    /** Windows paths compare case-insensitively, with either separator and with or without `\\?\`. */
    private fun isWithin(path: String, root: String): Boolean {
        val candidate = normalise(path)
        val base = normalise(root)
        return base.isNotEmpty() && (candidate == base || candidate.startsWith("$base/"))
    }

    private fun normalise(path: String): String =
        path.removePrefix("""\\?\""").replace('\\', '/').trimEnd('/').lowercase()
}
