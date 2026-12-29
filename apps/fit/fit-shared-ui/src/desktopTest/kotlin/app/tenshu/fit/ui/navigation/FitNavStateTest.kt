package app.tenshu.fit.ui.navigation

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame

/**
 * Turning an Android phone recreates the activity: the composition is torn down and built again, and
 * the activity's `ViewModelStore` is kept. These tests model exactly that pair, the composition going
 * away while the owner stays, which is what used to land Fit back on its start screen.
 */
@OptIn(ExperimentalTestApi::class)
class FitNavStateTest {

    private class Owner : ViewModelStoreOwner {
        override val viewModelStore = ViewModelStore()
    }

    @Test
    fun theWorkoutDetailSurvivesTheCompositionBeingRebuilt() = runComposeUiTest {
        val owner = Owner()
        var composed by mutableStateOf(true)
        var state: FitNavState? = null
        setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                if (composed) state = rememberFitNavState()
            }
        }
        waitForIdle()
        val deep = listOf<Destination>(Destination.History, Destination.WorkoutDetail("run-1"))
        state!!.backStack.clear()
        state!!.backStack.addAll(deep)

        val before = state
        composed = false
        waitForIdle()
        composed = true
        waitForIdle()

        assertSame(before, state, "the rebuilt composition must be handed the same holder")
        assertEquals(deep, state!!.backStack.toList())
    }

    @Test
    fun aClearedOwnerStartsAgainAtHome() = runComposeUiTest {
        val first = Owner()
        var owner by mutableStateOf(first)
        var state: FitNavState? = null
        setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                state = rememberFitNavState()
            }
        }
        waitForIdle()
        val old = state
        state!!.backStack.add(Destination.Licences)

        first.viewModelStore.clear()
        owner = Owner()
        waitForIdle()

        assertNotSame(old, state)
        assertEquals(listOf<Destination>(Destination.Home), state!!.backStack.toList())
    }
}
