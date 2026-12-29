package org.tenshu.core.mapregion

/**
 * The catalog's whole-world region (`global`: the planet capped at z14, ~70 GB), which every device
 * may **stream** and none may be offered to **download** (`maps-region-delivery.md` §6.1).
 *
 * ⚠⚠ Recognised by its coverage box, never by its id: a box of `-180,-90,180,90` (or wider) is the world,
 * the same rule `scripts/tiles-build.sh` uses to link the planet in as `global`. One rule in the build and
 * in the apps, so a catalog row the build treated as the planet is the row the apps refuse to offer, under
 * any id. A row with no coverage (the install index has none) or an unreadable one is not the world.
 */
object WholeWorldRegion {

    /** Whether a catalog row whose coverage is [coverage] (`west,south,east,north`) is the whole world. */
    fun isWholeWorld(coverage: String?): Boolean {
        val parts = coverage?.split(",")?.map { it.trim().toDoubleOrNull() ?: return false } ?: return false
        if (parts.size != 4) return false
        val (west, south, east, north) = parts
        return west <= -180.0 && south <= -90.0 && east >= 180.0 && north >= 90.0
    }
}

/** Whether this catalog row is the whole-world region, which may be streamed and is never offered to download. */
val RegionEntry.isWholeWorld: Boolean get() = WholeWorldRegion.isWholeWorld(coverage.get())
