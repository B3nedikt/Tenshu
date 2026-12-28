package app.tenshu.control.ui.navigation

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
 * away while the owner stays, which is what used to land Control back on Home.
 *
 * `App` detects the landing again on every new composition, so each rebuild here may hand the
 * holder a different start destination: [start] is that freshly detected value.
 */
@OptIn(ExperimentalTestApi::class)
class ControlNavStateTest {

    private class Owner : ViewModelStoreOwner {
        override val viewModelStore = ViewModelStore()
    }

    @Test
    fun theSettingsSubpageSurvivesTheCompositionBeingRebuilt() = runComposeUiTest {
        val owner = Owner()
        var composed by mutableStateOf(true)
        var state: ControlNavState? = null
        setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                if (composed) state = rememberControlNavState(Destination.Home)
            }
        }
        waitForIdle()
        state!!.backStack.clear()
        state!!.backStack.add(Destination.Settings)
        state!!.backStack.add(Destination.Sync)

        val before = state
        composed = false
        waitForIdle()
        composed = true
        waitForIdle()

        assertSame(before, state, "the rebuilt composition must be handed the same holder")
        assertEquals(listOf(Destination.Settings, Destination.Sync), state!!.backStack.toList())
    }

    @Test
    fun aDeepLinkReadAgainOnRebuildDoesNotReplaceTheKeptStack() = runComposeUiTest {
        val owner = Owner()
        var composed by mutableStateOf(true)
        var state: ControlNavState? = null
        // The recreated activity reads the same notification deep link from its launch intent.
        setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                if (composed) state = rememberControlNavState(Destination.Notifications)
            }
        }
        waitForIdle()
        // The user leaves the notification for the Settings tab.
        state!!.backStack.clear()
        state!!.backStack.add(Destination.Settings)

        composed = false
        waitForIdle()
        composed = true
        waitForIdle()

        assertEquals(listOf<Destination>(Destination.Settings), state!!.backStack.toList())
    }

    @Test
    fun aLockedLandingOnRebuildReplacesAKeptStack() = runComposeUiTest {
        val owner = Owner()
        var composed by mutableStateOf(true)
        var start by mutableStateOf<Destination>(Destination.Home)
        var state: ControlNavState? = null
        setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                if (composed) state = rememberControlNavState(start)
            }
        }
        waitForIdle()
        state!!.backStack.add(Destination.Sync)

        composed = false
        waitForIdle()
        start = Destination.Locked
        composed = true
        waitForIdle()

        // ⚠⚠ A kept stack must never step past unlock.
        assertEquals(listOf<Destination>(Destination.Locked), state!!.backStack.toList())
    }

    @Test
    fun aClearedOwnerStartsAgainAtTheDetectedLanding() = runComposeUiTest {
        val first = Owner()
        var owner by mutableStateOf(first)
        var state: ControlNavState? = null
        setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                state = rememberControlNavState(Destination.Welcome)
            }
        }
        waitForIdle()
        val old = state
        state!!.backStack.add(Destination.PairingWizard)

        first.viewModelStore.clear()
        owner = Owner()
        waitForIdle()

        assertNotSame(old, state)
        assertEquals(listOf<Destination>(Destination.Welcome), state!!.backStack.toList())
    }
}
