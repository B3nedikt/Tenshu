package app.tenshu.maps.ui.screens.places

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.tenshu.maps.composeVmTest
import app.tenshu.maps.data.PlaceRepository
import app.tenshu.maps.model.Place
import app.tenshu.maps.model.SavedList
import app.tenshu.ui.theme.TenshuTheme
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Every control on the Places screen does something (`control-cross-app-open.md` CO-D7: a tap
 * that does nothing is worse than no control).
 *
 * The search button and the "Add a place" / "New list" rows had no handler; they were removed
 * rather than wired, because search waits on forward geocoding (`maps-app.md` D4) and neither a
 * hand-made place nor a saved list has anywhere to live yet. The tests pin the exact set of
 * clickable controls on a fresh realm, so a dead one coming back changes the count, and they tap
 * each one that remains.
 */
@OptIn(ExperimentalTestApi::class)
class PlacesScreenControlsTest {

    /** A fresh realm: no places, no saved lists. */
    private object EmptyRepository : PlaceRepository {
        override fun places(): Flow<List<Place>> = flowOf(emptyList())
        override fun savedLists(): Flow<List<SavedList>> = flowOf(emptyList())
        override suspend fun place(id: String): Place? = null
        override suspend fun setSaved(id: String, saved: Boolean) = Unit
    }

    private fun ComposeUiTest.showPlaces(vm: PlacesViewModel, onOpenRegions: () -> Unit = {}) {
        setContent {
            TenshuTheme {
                PlacesScreen(
                    viewModel = vm,
                    today = LocalDate(2026, 11, 27),
                    onOpenPlace = {},
                    onOpenRegions = onOpenRegions,
                )
            }
        }
    }

    @Test
    fun theTopBarHasNoSearchButtonAndItsSettingsButtonOpensRegions() = composeVmTest { vms ->
        val vm = vms.own(PlacesViewModel(EmptyRepository))
        var regionsOpened = 0
        showPlaces(vm) { regionsOpened++ }

        onAllNodesWithContentDescription("Search").assertCountEquals(0)
        onNodeWithContentDescription("Settings").performClick()
        assertEquals(1, regionsOpened)
    }

    @Test
    fun anEmptyYourPlacesTabOffersNoAddRowAndSaysWherePlacesComeFrom() = composeVmTest { vms ->
        val vm = vms.own(PlacesViewModel(EmptyRepository))
        showPlaces(vm)

        onNodeWithText("No places yet", substring = true).assertExists()
        onAllNodesWithText("Add a place").assertCountEquals(0)
        // Four tabs and the settings button: nothing else on the screen takes a tap.
        onAllNodes(hasClickAction()).assertCountEquals(5)
    }

    @Test
    fun anEmptySavedTabOffersNoNewListRow() = composeVmTest { vms ->
        val vm = vms.own(PlacesViewModel(EmptyRepository))
        showPlaces(vm)

        onNodeWithText("Saved").performClick()
        waitForIdle()
        assertEquals(MapsTab.Saved, vm.uiState.value.tab)

        onNodeWithText("Saved lists arrive", substring = true).assertExists()
        onAllNodesWithText("New list").assertCountEquals(0)
        onAllNodes(hasClickAction()).assertCountEquals(5)
    }

    @Test
    fun aForYouCardOffersSaveAndNoDismiss() = composeVmTest { vms ->
        val repo = app.tenshu.maps.data.MockPlaceRepository()
        val vm = vms.own(PlacesViewModel(repo))
        showPlaces(vm)

        onNodeWithText("For you").performClick()
        waitForIdle()
        val cards = vm.uiState.value.recommended.size
        kotlin.test.assertTrue(cards > 0, "the mock recommends places")

        onAllNodesWithText("Dismiss").assertCountEquals(0)
        // Tabs, settings, and one Save per card: a card offers nothing else to tap.
        onAllNodes(hasClickAction()).assertCountEquals(5 + cards)
    }

    @Test
    fun contributeCardsDescribeWithoutPretendingToBeTappable() = composeVmTest { vms ->
        val vm = vms.own(PlacesViewModel(EmptyRepository))
        showPlaces(vm)

        onNodeWithText("Contribute").performClick()
        waitForIdle()
        assertEquals(MapsTab.Contribute, vm.uiState.value.tab)
        onAllNodes(hasClickAction()).assertCountEquals(5)
    }
}
