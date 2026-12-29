package app.tenshu.contacts.ui.navigation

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
 * away while the owner stays, which is what used to land Contacts back on its start screen.
 */
@OptIn(ExperimentalTestApi::class)
class ContactsNavStateTest {

    private class Owner : ViewModelStoreOwner {
        override val viewModelStore = ViewModelStore()
    }

    @Test
    fun theContactDetailSurvivesTheCompositionBeingRebuilt() = runComposeUiTest {
        val owner = Owner()
        var composed by mutableStateOf(true)
        var state: ContactsNavState? = null
        setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                if (composed) state = rememberContactsNavState()
            }
        }
        waitForIdle()
        val deep = listOf<Destination>(Destination.Contacts, Destination.ContactDetail("ada"))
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
    fun aClearedOwnerStartsAgainAtContacts() = runComposeUiTest {
        val first = Owner()
        var owner by mutableStateOf(first)
        var state: ContactsNavState? = null
        setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                state = rememberContactsNavState()
            }
        }
        waitForIdle()
        val old = state
        state!!.backStack.add(Destination.Licences)

        first.viewModelStore.clear()
        owner = Owner()
        waitForIdle()

        assertNotSame(old, state)
        assertEquals(listOf<Destination>(Destination.Contacts), state!!.backStack.toList())
    }
}
