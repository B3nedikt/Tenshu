package org.tenshu.core.ingest

/**
 * Tenshu Drive's own macOS File Provider mount. Its contents are already in the realm, so neither
 * backup nor folder upload may read from it. Takes a path as given: a caller holding a real file
 * also checks the resolved path, so a symlink cannot hide the mount.
 */
object TenshuDriveLocation {
    // Either separator: a desktop JVM on Windows hands over `\`-separated paths.
    private val MOUNT =
        Regex("""(^|[/\\])Library[/\\]CloudStorage[/\\]TenshuDrive(-[^/\\]*)?([/\\]|$)""", RegexOption.IGNORE_CASE)

    fun contains(path: String): Boolean = MOUNT.containsMatchIn(path)
}
