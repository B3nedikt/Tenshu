package app.tenshu.control.bridge

import org.tenshu.core.file.GetStoredThumbnail

/**
 * §4.1's rule for a member's placements (`drive-shared-placements.md`), shared by every surface that draws them outside
 * the Drive app: the Linux mount, Finder and Explorer (desktop) and the Android picker (PL5). Pure, so it is tested
 * once, on the JVM.
 */
object MemberPlacements {

    /** A `Placement` row, as `listPlacements` gives it. */
    data class Placement(val realmId: String, val parentPath: String, val name: String)

    /** One read: the placements the mount draws, by where, and the owner's shared folders (for their emblem). */
    class Shown(val member: Map<String, Placement>, val ownerShared: Set<String>)

    /**
     * §4.1's rule, positive: a placement is drawn only for a realm the account is a **member** of, that has not ended.
     * The rest are the owner's: their paths are real personal folders, drawn as themselves with a shared emblem.
     *
     * Each is drawn at its recorded path; at the top level when that parent no longer exists (§4.8, as Drive's
     * `placementsShownIn`); and not at all where a personal entry has the same path (that entry wins, as Drive's list
     * shows it; `placeSharedRealm` refuses to make such a clash, so it is a race, logged by the caller).
     */
    fun shown(
        placements: List<Placement>,
        memberRealms: Set<String>,
        ownerRealms: Set<String>,
        ended: Set<String>,
        personalPaths: Map<String, Boolean>,
        clash: (Placement, String) -> Unit = { _, _ -> },
    ): Shown {
        val member = LinkedHashMap<String, Placement>()
        for (p in placements.sortedBy { it.realmId }) {
            if (p.realmId !in memberRealms || p.realmId in ownerRealms || p.realmId in ended) continue
            if (p.name.isEmpty() || '/' in p.name || p.name == "." || p.name == "..") continue
            val parent = normalise(p.parentPath)
            val drawnIn = if (parent == "/" || personalPaths[parent] == true) parent else "/"
            val path = childPath(drawnIn, p.name)
            if (path in personalPaths || path in member) {
                clash(p, path)
                continue
            }
            member[path] = p
        }
        val ownerShared = placements.filter { it.realmId in ownerRealms }
            .map { childPath(normalise(it.parentPath), it.name) }
            .toSet()
        return Shown(member, ownerShared)
    }

    /** [name] in the folder [parent]: `/` is the top level. */
    fun childPath(parent: String, name: String): String = "${parent.trimEnd('/')}/$name"

    private fun normalise(path: String): String = "/" + path.trim('/')
}

/**
 * The stored class a [maxEdge]-pixel request is answered from, among the [held] ones (PL1c): the smallest that covers
 * it, else the largest there is, as [bestStoredClass] does for personal files. Null when the realm holds none.
 */
fun sharedThumbnailClass(maxEdge: Int, held: List<String>): String? {
    val bySize = listOf(
        GetStoredThumbnail.CLASS_LIST to GetStoredThumbnail.LIST_PX,
        GetStoredThumbnail.CLASS_LARGE to GetStoredThumbnail.LARGE_PX,
        GetStoredThumbnail.CLASS_XLARGE to GetStoredThumbnail.XLARGE_PX,
    ).filter { it.first in held }
    return (bySize.firstOrNull { it.second >= maxEdge } ?: bySize.lastOrNull())?.first
}
