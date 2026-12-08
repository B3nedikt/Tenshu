package app.tenshu.drive.ui.screens.shared

/**
 * Where *Add to My Drive* puts a share, and what it is called there (`drive-shared-placements.md` §4.2, §8 Q1).
 *
 * ⚠ A name already used at that level gets a number, never the same path: `followSharedRoots` matches placements by
 * path, so a personal folder at a placement's path would drag it along when that folder moves.
 */
object PlacementNames {

    /** The top level of My Drive, where *Add* places a share unless the user moves it. */
    const val ROOT: String = "/"

    private const val MAX_NUMBERED = 99

    /** `name`, then `name (2)` … `name (99)`, in the order *Add* tries them. */
    fun candidates(name: String): List<String> = listOf(name) + (2..MAX_NUMBERED).map { "$name ($it)" }

    fun pathOf(parentPath: String, name: String): String =
        if (parentPath == ROOT || parentPath.isEmpty()) "/$name" else "${parentPath.trimEnd('/')}/$name"
}
