package app.tenshu.maps.ui.screens.detail

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import app.tenshu.maps.data.MockPlaceRepository
import app.tenshu.maps.model.Place
import app.tenshu.maps.model.PlaceSection
import app.tenshu.ui.theme.TenshuTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A place page offers only actions that do something (`control-cross-app-open.md` CO-D7). Edit,
 * Directions and Share were drawn with no handler and are gone: renaming lives in Timeline, and a
 * navigation hand-off is deferred with the Navigate tab (`maps-app.md` §4.4).
 */
@OptIn(ExperimentalTestApi::class)
class PlaceDetailActionsTest {

    private fun placeIn(section: PlaceSection): Place =
        runBlocking { MockPlaceRepository().places().first().first { it.section == section } }

    @Test
    fun yourPlaceOffersNoEditDirectionsOrShare() = runComposeUiTest {
        val place = placeIn(PlaceSection.Yours)
        setContent { TenshuTheme { PlaceDetailContent(place = place, today = LocalDate(2026, 11, 28), onBack = {}, onToggleSaved = {}) } }

        for (label in listOf("Edit", "Directions", "Share")) onAllNodesWithText(label).assertCountEquals(0)
        onAllNodesWithText("hand off to your", substring = true).assertCountEquals(0)
    }

    @Test
    fun anotherPlaceOffersSaveAndItWorks() = runComposeUiTest {
        val place = placeIn(PlaceSection.Recommended).copy(saved = false)
        val toggles = mutableListOf<Boolean>()
        setContent { TenshuTheme { PlaceDetailContent(place = place, today = LocalDate(2026, 11, 28), onBack = {}, onToggleSaved = { toggles += it }) } }

        for (label in listOf("Directions", "Share")) onAllNodesWithText(label).assertCountEquals(0)
        onNodeWithText("Save").performClick()
        assertEquals(listOf(true), toggles)
    }
}
