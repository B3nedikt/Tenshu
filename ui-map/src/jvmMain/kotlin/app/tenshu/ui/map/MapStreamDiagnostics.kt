package app.tenshu.ui.map

import app.tenshu.diagnostics.Diagnostics
import java.util.concurrent.ConcurrentHashMap

private val reportedZoomDrops: MutableSet<String> = ConcurrentHashMap.newKeySet()

/**
 * Records that a route was too spread for some zooms, once per region and zoom set per process.
 *
 * ⚠⚠ [Diagnostics] is a 500-item ring shared with Timeline's capture breadcrumbs, so a route reopened
 * many times must not evict them. ⚠ The message names no region: this log can be uploaded for review.
 */
internal fun reportDroppedZooms(regionId: String, zooms: Set<Int>) {
    if (zooms.isEmpty() || !reportedZoomDrops.add("$regionId:$zooms")) return
    Diagnostics.w(
        tag = "mapstream",
        message = "route too spread for zooms $zooms; drawing their parent tiles instead",
        code = "mapstream_zoom_dropped",
    )
}
