package app.tenshu.fit.ui

import app.tenshu.fit.ui.navigation.Destination
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.tenshu.core.common.app.OpenTargetInbox
import org.tenshu.core.entity.DataId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * What Fit will and will not open when another app names a row (TT-2b).
 *
 * ⚠⚠ **Fit is a smoke-gate canary** (HR #8) — the gate installs it but never rebuilds it, so this
 * route is not exercised on the emulator. These assertions and a maintainer's own device are the
 * only things standing behind it.
 */
class OpenTargetRoutingTest {

    private fun id(type: String, key: String) =
        DataId.StringDataId.create(context = null, type = type, keyValue = key)

    @Test
    fun aWorkoutOpensItsDetailScreen() {
        assertEquals(
            Destination.WorkoutDetail("workout-7"),
            destinationForTarget(id("tenshu/health/workout", "workout-7")),
        )
    }

    @Test
    fun somethingElseIsIgnored() {
        // ⚠ Opening `WorkoutDetail` on a `placeId` would be a plausible-looking wrong screen —
        // much harder to notice than a tap that refuses.
        assertNull(destinationForTarget(id("tenshu/place/place", "place-7")))
        assertNull(destinationForTarget(id("tenshu/health/workout", "")))
    }

    @Test
    fun aWorkoutFromAnotherAppReplacesTheBackStack() = runBlocking {
        // ⚠⚠ CO-D11: pushing left `[History, WorkoutDetail]`, so back went into Fit's History
        // instead of returning to the app that sent the user. Through the inbox the shell hands over.
        val inbox = OpenTargetInbox()
        inbox.deliver(id("tenshu/health/workout", "workout-7"))
        val backStack = mutableListOf<Destination>(Destination.History, Destination.BatchImport)

        backStack.receiveOpenTarget(inbox.unhandledTargets.first())

        assertEquals(listOf<Destination>(Destination.WorkoutDetail("workout-7")), backStack)
    }

    @Test
    fun aTargetThatIsNotFitsLeavesTheBackStackAlone() {
        val backStack = mutableListOf<Destination>(Destination.Home)
        backStack.receiveOpenTarget(id("tenshu/place/place", "place-7"))
        assertEquals(listOf<Destination>(Destination.Home), backStack)
    }
}
