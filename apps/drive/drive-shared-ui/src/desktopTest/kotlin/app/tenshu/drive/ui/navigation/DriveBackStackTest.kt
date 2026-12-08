package app.tenshu.drive.ui.navigation

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A configuration change destroys the composition and keeps the activity's `ViewModelStore`, so
 * that is the pair these tests model: the composition goes away, the owner stays.
 */
@OptIn(ExperimentalTestApi::class)
class DriveBackStackTest {

    private class Owner : ViewModelStoreOwner {
        override val viewModelStore = ViewModelStore()
    }

    @Test
    fun theStackSurvivesTheCompositionBeingRebuilt() = runDesktopComposeUiTest {
        val owner = Owner()
        var composed by mutableStateOf(true)
        var stack: SnapshotStateList<Destination>? = null
        setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                if (composed) stack = rememberDriveBackStack()
            }
        }
        waitForIdle()
        val preview = Destination.FilePreview("/Holiday/beach.jpg")
        stack!!.add(Destination.Folder("/Holiday"))
        stack!!.add(preview)

        composed = false
        waitForIdle()
        composed = true
        waitForIdle()

        assertEquals(listOf(Destination.Home, Destination.Folder("/Holiday"), preview), stack!!.toList())
    }

    @Test
    fun aClearedOwnerStartsAgainAtHome() = runDesktopComposeUiTest {
        val first = Owner()
        var owner by mutableStateOf(first)
        var stack: SnapshotStateList<Destination>? = null
        setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                stack = rememberDriveBackStack()
            }
        }
        waitForIdle()
        stack!!.add(Destination.Settings)

        first.viewModelStore.clear()
        owner = Owner()
        waitForIdle()

        assertEquals(listOf<Destination>(Destination.Home), stack!!.toList())
    }
}
