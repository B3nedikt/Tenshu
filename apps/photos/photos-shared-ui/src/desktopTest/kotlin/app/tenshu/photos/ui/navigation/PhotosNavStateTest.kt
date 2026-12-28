package app.tenshu.photos.ui.navigation

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import app.tenshu.photos.model.Photo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame

/**
 * Turning an Android phone recreates the activity: the composition is torn down and built again, and
 * the activity's `ViewModelStore` is kept. These tests model exactly that pair, the composition going
 * away while the owner stays, which is what used to land Photos back on the feed.
 */
@OptIn(ExperimentalTestApi::class)
class PhotosNavStateTest {

    private class Owner : ViewModelStoreOwner {
        override val viewModelStore = ViewModelStore()
    }

    private fun photo(i: Int) = Photo("/Camera/p$i.jpg", 1_000L - i, isVideo = false)

    @Test
    fun theOpenScreenAndItsRowsSurviveTheCompositionBeingRebuilt() = runComposeUiTest {
        val owner = Owner()
        var composed by mutableStateOf(true)
        var state: PhotosNavState? = null
        setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                if (composed) state = rememberPhotosNavState()
            }
        }
        waitForIdle()
        val album = listOf(photo(1), photo(2), photo(3))
        val viewer = Destination.Viewer(PhotoCollection.Fixed, index = 2)
        state!!.backStack.selectTop(Destination.Collections)
        state!!.backStack.add(Destination.Smart("year-2026"))
        state!!.viewerPhotos = album
        state!!.backStack.add(viewer)

        val before = state
        composed = false
        waitForIdle()
        composed = true
        waitForIdle()

        assertSame(before, state, "the rebuilt composition must be handed the same holder")
        assertEquals(
            listOf(Destination.Collections, Destination.Smart("year-2026"), viewer),
            state!!.backStack.toList(),
        )
        // ⚠⚠ The route alone is not enough: a Fixed viewer restored without its rows is an empty pager.
        assertEquals(album, state!!.viewerPhotos)
    }

    @Test
    fun thePlacesMapRouteIsKeptWhenTheCompositionIsRebuilt() = runComposeUiTest {
        val owner = Owner()
        var composed by mutableStateOf(true)
        var state: PhotosNavState? = null
        setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                if (composed) state = rememberPhotosNavState()
            }
        }
        waitForIdle()
        state!!.backStack.selectTop(Destination.Collections)
        state!!.backStack.add(Destination.PlacesMap)

        composed = false
        waitForIdle()
        composed = true
        waitForIdle()

        assertEquals(listOf(Destination.Collections, Destination.PlacesMap), state!!.backStack.toList())
    }

    @Test
    fun aClearedOwnerStartsAgainAtTheFeed() = runComposeUiTest {
        val first = Owner()
        var owner by mutableStateOf(first)
        var state: PhotosNavState? = null
        setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                state = rememberPhotosNavState()
            }
        }
        waitForIdle()
        val old = state
        state!!.backStack.add(Destination.Settings)
        state!!.viewerPhotos = listOf(photo(1))

        first.viewModelStore.clear()
        owner = Owner()
        waitForIdle()

        assertNotSame(old, state)
        assertEquals(listOf<Destination>(Destination.Feed), state!!.backStack.toList())
        assertEquals(emptyList(), state!!.viewerPhotos)
    }
}
