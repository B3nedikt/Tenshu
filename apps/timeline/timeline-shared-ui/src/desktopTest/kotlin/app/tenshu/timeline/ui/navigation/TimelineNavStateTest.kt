package app.tenshu.timeline.ui.navigation

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import app.tenshu.timeline.ui.screens.home.HomeTab
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame

/**
 * Turning an Android phone recreates the activity: the composition is torn down and built again, and
 * the activity's `ViewModelStore` is kept. These tests model exactly that pair, the composition going
 * away while the owner stays, which is what used to land Timeline back on Home.
 */
@OptIn(ExperimentalTestApi::class)
class TimelineNavStateTest {

    private class Owner : ViewModelStoreOwner {
        override val viewModelStore = ViewModelStore()
    }

    @Test
    fun theTripDetailSurvivesTheCompositionBeingRebuilt() = runComposeUiTest {
        val owner = Owner()
        var composed by mutableStateOf(true)
        var state: TimelineNavState? = null
        setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                if (composed) state = rememberTimelineNavState()
            }
        }
        waitForIdle()
        state!!.backStack.add(Destination.TripDetail("trip-1"))
        state!!.backStack.add(Destination.TripRoute("trip-1"))

        val before = state
        composed = false
        waitForIdle()
        composed = true
        waitForIdle()

        assertSame(before, state, "the rebuilt composition must be handed the same holder")
        assertEquals(
            listOf(Destination.Home, Destination.TripDetail("trip-1"), Destination.TripRoute("trip-1")),
            state!!.backStack.toList(),
        )
    }

    @Test
    fun theSelectedHomeSurfaceSurvivesTheCompositionBeingRebuilt() = runComposeUiTest {
        val owner = Owner()
        var composed by mutableStateOf(true)
        var state: TimelineNavState? = null
        setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                if (composed) state = rememberTimelineNavState()
            }
        }
        waitForIdle()
        state!!.tab.value = HomeTab.Places

        composed = false
        waitForIdle()
        composed = true
        waitForIdle()

        // ⚠⚠ The route alone is not enough: Places and Activities are surfaces of Home, not routes.
        assertEquals(listOf<Destination>(Destination.Home), state!!.backStack.toList())
        assertEquals(HomeTab.Places, state!!.tab.value)
    }

    @Test
    fun aClearedOwnerStartsAgainAtHome() = runComposeUiTest {
        val first = Owner()
        var owner by mutableStateOf(first)
        var state: TimelineNavState? = null
        setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                state = rememberTimelineNavState()
            }
        }
        waitForIdle()
        val old = state
        state!!.backStack.add(Destination.Settings)
        state!!.tab.value = HomeTab.Activities

        first.viewModelStore.clear()
        owner = Owner()
        waitForIdle()

        assertNotSame(old, state)
        assertEquals(listOf<Destination>(Destination.Home), state!!.backStack.toList())
        assertEquals(HomeTab.Home, state!!.tab.value)
    }
}
