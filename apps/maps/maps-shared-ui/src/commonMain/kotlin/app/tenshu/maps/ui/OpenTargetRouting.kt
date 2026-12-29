package app.tenshu.maps.ui

import app.tenshu.maps.ui.navigation.Destination
import app.tenshu.ui.navigation.enterFromAnotherApp
import org.tenshu.core.entity.DataId
import org.tenshu.core.get

/**
 * The place a cross-app open names, or `null` when this target is not Maps' to show
 * (`control-cross-app-open.md` TT-2b).
 *
 * ⚠ Maps is the **fallback** handler for a place — Timeline is preferred, because a cited place
 * almost always came from a moment. Maps is reached only on a device where Timeline is not
 * installed, which is exactly why the candidate list is ordered rather than a single winner.
 */
internal fun destinationForTarget(target: DataId): Destination? {
    val id = target as? DataId.StringDataId ?: return null
    if (id.type.get() != PLACE_TYPE) return null
    return id.keyValue.get().takeIf { it.isNotEmpty() }?.let(Destination::PlaceDetail)
}

/**
 * One cross-app open, applied: the place it names becomes the **only** entry
 * (`control-cross-app-open.md` CO-D11), and a target that is not this app's leaves the stack alone.
 *
 * ⚠⚠ Replaces, never pushes. Pushing left this app's root underneath, so back went into the app
 * instead of returning the user to the one that sent them.
 */
internal fun MutableList<Destination>.receiveOpenTarget(target: DataId) {
    destinationForTarget(target)?.let { enterFromAnotherApp(it) }
}

private const val PLACE_TYPE = "tenshu/place/place"
