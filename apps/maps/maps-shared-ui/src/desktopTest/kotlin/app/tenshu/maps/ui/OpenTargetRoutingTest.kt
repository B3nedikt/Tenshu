package app.tenshu.maps.ui

import app.tenshu.maps.ui.navigation.Destination
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.tenshu.core.common.app.OpenTargetInbox
import org.tenshu.core.entity.DataId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What Maps opens when another app names a row, and what that does to its back stack (TT-2b). */
class OpenTargetRoutingTest {

    private fun id(type: String, key: String) =
        DataId.StringDataId.create(context = null, type = type, keyValue = key)

    @Test
    fun aPlaceOpensItsDetailScreen() {
        assertEquals(
            Destination.PlaceDetail("place-7"),
            destinationForTarget(id("tenshu/place/place", "place-7")),
        )
    }

    @Test
    fun somethingElseIsIgnored() {
        assertNull(destinationForTarget(id("tenshu/health/workout", "workout-7")))
        assertNull(destinationForTarget(id("tenshu/place/place", "")))
    }

    @Test
    fun aPlaceFromAnotherAppReplacesTheBackStack() = runBlocking {
        // ⚠⚠ CO-D11: `[Places, Regions, PlaceDetail]` would send back into Maps instead of out of
        // it. Through the inbox the shell hands over, so the flow `App` collects is the one tested.
        val inbox = OpenTargetInbox()
        inbox.deliver(id("tenshu/place/place", "place-7"))
        val backStack = mutableListOf<Destination>(Destination.Places, Destination.Regions)

        backStack.receiveOpenTarget(inbox.unhandledTargets.first())

        assertEquals(listOf<Destination>(Destination.PlaceDetail("place-7")), backStack)
    }

    @Test
    fun aTargetThatIsNotMapsLeavesTheBackStackAlone() {
        val backStack = mutableListOf<Destination>(Destination.Places, Destination.Regions)
        backStack.receiveOpenTarget(id("tenshu/health/workout", "workout-7"))
        assertEquals(listOf(Destination.Places, Destination.Regions), backStack)
    }
}
