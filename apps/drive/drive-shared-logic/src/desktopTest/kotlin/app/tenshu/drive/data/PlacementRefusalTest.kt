package app.tenshu.drive.data

import app.tenshu.error.ErrorCopyKey
import kotlinx.coroutines.test.runTest
import org.tenshu.core.InvalidParameter
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.sync.PlaceSharedRealm
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `drive-shared-placements.md` §16: Control's typed `placeSharedRealm` refusals reach Drive as their own errors, so a
 * move into the Trash or into another share says why instead of "something went wrong".
 */
class PlacementRefusalTest {

    @Test
    fun eachRefusalBecomesDrivesOwnError_andAnythingElseKeepsItsKey() = runTest {
        val ctx = TestProxy(schemaRegistry = createSyntheticTestRegistry(), coroutineScope = backgroundScope).tContext
        fun refused(kind: PlaceSharedRealm.Refusal.Kind) = PlaceSharedRealm.Refusal.carrier(kind)
            .let { (name, reason) -> InvalidParameter.create(ctx, name, reason) }.placementError()

        assertEquals(
            mapOf(
                PlaceSharedRealm.Refusal.Kind.TRASH to RepositoryError.PlacementRefused(PlacementRefusal.TRASH),
                PlaceSharedRealm.Refusal.Kind.INSIDE_SHARE to RepositoryError.PlacementRefused(PlacementRefusal.INSIDE_SHARE),
                PlaceSharedRealm.Refusal.Kind.NAME_TAKEN to RepositoryError.AlreadyExists,
                PlaceSharedRealm.Refusal.Kind.BAD_NAME to RepositoryError.InvalidName,
                PlaceSharedRealm.Refusal.Kind.PARENT_GONE to RepositoryError.PlacementRefused(PlacementRefusal.PARENT_GONE),
                PlaceSharedRealm.Refusal.Kind.ENDED to RepositoryError.PlacementRefused(PlacementRefusal.ENDED),
            ),
            PlaceSharedRealm.Refusal.Kind.entries.associateWith { refused(it) },
        )
        // Any other invalid parameter (and an older Control's untyped failure): its derived key, as before.
        val other = InvalidParameter.create(ctx, PlaceSharedRealm.Params.NAME, InvalidParameter.Reasons.EMPTY).placementError()
        assertEquals(RepositoryError.Unknown(ErrorCopyKey("error_operation_invalid_parameter")), other)
    }

    @Test
    fun eachReasonHasItsOwnDriveKey() {
        val keys = PlacementRefusal.entries.map { RepositoryError.PlacementRefused(it).copyKey() }
        assertEquals(PlacementRefusal.entries.size, keys.toSet().size)
        keys.forEach { assertTrue(it.value.startsWith("error_drive_placement_"), it.value) }
    }

    @Test
    fun theOwnersBadge_leavesAShareWhoseSharingWasStopped() {
        val owned = listOf(SharedFolderModel("o1", "Holiday", "/Travel"), SharedFolderModel("o2", "Work", "/"))
        assertEquals(setOf("/Travel/Holiday", "/Work"), ownerBadgePaths(owned, stopped = emptySet()))
        assertEquals(setOf("/Work"), ownerBadgePaths(owned, stopped = setOf("o1")))
    }
}
