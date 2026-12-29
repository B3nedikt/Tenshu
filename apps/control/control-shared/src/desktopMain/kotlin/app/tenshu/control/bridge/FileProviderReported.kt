package app.tenshu.control.bridge

/**
 * What the File Provider extension has been handed: each item's content version as of the last time
 * it crossed the bridge (`desktop-macos-integration.md` §6b).
 *
 * A recursive folder delete arrives as one request, and the engine removes the whole subtree. This is
 * how the bridge tells a subtree Finder was shown from one that has since gained or changed files on
 * another device: an item that is not here at its current version has never been offered to Finder.
 *
 * ⚠ In memory, like the change feed. After a restart nothing is known until the first whole listing,
 * and [unreportedAmong] says so (`null`) instead of calling everything unreported.
 *
 * ⚠ "Handed to the extension" is the most this can know. Whether the user ever opened the folder is
 * not something the system tells a provider.
 */
internal class FileProviderReported {
    private val contentVersions = HashMap<String, String>()
    private var wholeRealmSeen = false

    /** The whole realm, as a feed refresh lists it: everything else is forgotten. */
    @Synchronized
    fun all(items: Collection<BridgeFileItem>) {
        contentVersions.clear()
        items.forEach { contentVersions[it.id] = it.contentVersion }
        wholeRealmSeen = true
    }

    /** One item on its way to the extension, in a listing or as the answer to a write. */
    @Synchronized
    fun one(item: BridgeFileItem) {
        contentVersions[item.id] = item.contentVersion
    }

    /** Those of [items] the extension has not been handed as they are now; `null` when that cannot be known yet. */
    @Synchronized
    fun unreportedAmong(items: Collection<BridgeFileItem>): List<BridgeFileItem>? =
        if (!wholeRealmSeen) null else items.filter { contentVersions[it.id] != it.contentVersion }
}
