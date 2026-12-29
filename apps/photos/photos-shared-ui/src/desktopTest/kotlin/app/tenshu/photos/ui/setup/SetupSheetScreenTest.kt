package app.tenshu.photos.ui.setup

import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import app.tenshu.photos.ui.setup.SetupSheet.Feature
import app.tenshu.photos.ui.setup.SetupSheet.Status
import app.tenshu.ui.theme.TenshuTheme
import androidx.paging.LoadState
import org.tenshu.inference.InferenceCapability
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `photos-feature-onboarding.md` §4: what the sheet draws and what its buttons answer. */
@OptIn(ExperimentalTestApi::class)
class SetupSheetScreenTest {

    private val sheet = SetupSheet.Sheet(
        rows = listOf(
            SetupSheet.Row(Feature.SEARCH, Status.OFF, mapOf("siglip" to 380_000_000L)),
            SetupSheet.Row(Feature.WORDS, Status.READY, emptyMap()),
            SetupSheet.Row(Feature.PEOPLE, Status.ON_ELSEWHERE, mapOf("arcface" to 100_000_000L)),
        ),
        backup = SetupSheet.Backup(enabled = false, videos = false),
    )

    /** §24: a new user's library is empty, and they are asked too. */
    @Test
    fun theSheetOpensOverAnEmptyLibraryButNotOverOneStillLoadingOrFailed() {
        val read = LoadState.NotLoading(endOfPaginationReached = true)
        assertTrue(setupSheetMayShow(photos = 0, refresh = read, selecting = false))
        assertTrue(setupSheetMayShow(photos = 5, refresh = LoadState.Loading, selecting = false))
        assertFalse(setupSheetMayShow(photos = 0, refresh = LoadState.Loading, selecting = false))
        assertFalse(setupSheetMayShow(photos = 0, refresh = LoadState.Error(Exception()), selecting = false))
        assertFalse(setupSheetMayShow(photos = 5, refresh = read, selecting = true))
    }

    /** On for the other devices with its model already here: the row says so, not *No download*. */
    @Test
    fun aRowOnElsewhereSaysItsModelIsAlreadyHere() = runComposeUiTest {
        fun row(missing: Map<String, Long>, hasModel: Boolean = true) =
            SetupSheet.Row(Feature.PEOPLE, Status.ON_ELSEWHERE, missing, hasModel = hasModel)
        setContent {
            Text("[" + statusNote(row(emptyMap())) + "]")
            Text("[" + statusNote(row(mapOf("arcface" to 100_000_000L))) + "]")
            Text("[" + statusNote(row(emptyMap(), hasModel = false)) + "]")
        }
        onNodeWithText("Turn on here too? · Already downloaded]", substring = true).assertExists()
        onNodeWithText("Turn on here too? · 100 MB]", substring = true).assertExists()
        onNodeWithText("Turn on here too? · No download]", substring = true).assertExists()
    }

    /** ⚠⚠ The first photo reloads a new user's empty feed: the open sheet and its ticks must outlast that. */
    @Test
    fun anOpenSheetKeepsItsTicksWhileTheFeedReloads() = runComposeUiTest {
        val inputs = SetupSheet.Inputs(
            answered = false,
            catalog = listOf(SetupSheet.CatalogEntry("siglip", Feature.SEARCH.capabilities.map { it.id }, 380_000_000L)),
            installedModelIds = emptySet(),
            consents = Feature.entries.flatMap { it.capabilities }.associateWith { SetupSheet.Consent(realm = false, device = false) },
        )
        val state = SetupSheetState(FixedSource(inputs))
        var show by mutableStateOf(true)
        setContent { TenshuTheme { SetupSheetHost(show = show, hasPhotos = false, state = state) } }
        state.refresh()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(setupRowTag(Feature.SEARCH)).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(setupRowTag(Feature.SEARCH)).performClick()

        show = false
        waitForIdle()
        onNodeWithTag(setupRowTag(Feature.SEARCH)).assertIsOn()

        show = true
        waitForIdle()
        onNodeWithTag(setupRowTag(Feature.SEARCH)).assertIsOn()
    }

    private class FixedSource(private val fixed: SetupSheet.Inputs) : SetupSheetSource {
        override suspend fun inputs() = fixed
        override suspend fun markAnswered() = true
        override suspend fun setUp(capabilities: List<InferenceCapability>, allowsCellular: Boolean) = SetUpOutcome.Started(emptyList())
        override suspend fun backUp(videos: Boolean) = true
        override suspend fun progress(): List<SetupProgress> = emptyList()
        override suspend fun setIndexingPaused(paused: Boolean) = Unit
    }

    @Test
    fun everySwitchStartsOffButAReadyOneIsOnAndFixed() = runComposeUiTest {
        setContent { TenshuTheme { SetupSheetScreen(sheet, onSkip = {}, onContinue = {}, offersMobileData = true) } }

        onNodeWithTag(setupRowTag(Feature.SEARCH)).assertIsOff()
        onNodeWithTag(setupRowTag(Feature.PEOPLE)).assertIsOff()
        onNodeWithTag(SETUP_BACKUP_TAG).assertIsOff()
        onNodeWithTag(SETUP_MOBILE_TAG).assertIsOff()
        onNodeWithTag(setupRowTag(Feature.WORDS)).assertIsOn().assertIsNotEnabled()
        onNodeWithTag(SETUP_TOTAL_TAG).assertTextEquals("Nothing to download")
    }

    @Test
    fun theTotalFollowsTheTickedRowsAndTheMobileDataChoice() = runComposeUiTest {
        setContent { TenshuTheme { SetupSheetScreen(sheet, onSkip = {}, onContinue = {}, offersMobileData = true) } }

        onNodeWithTag(setupRowTag(Feature.SEARCH)).performClick()
        onNodeWithTag(SETUP_TOTAL_TAG).assertTextEquals("380 MB to download, waits for Wi-Fi")

        onNodeWithTag(SETUP_MOBILE_TAG).performClick()
        onNodeWithTag(SETUP_TOTAL_TAG).assertTextEquals("380 MB to download")
    }

    /** Continue with nothing on is Skip (§4). */
    @Test
    fun continueWithNothingOnIsSkip() = runComposeUiTest {
        var skipped = 0
        var continued: SetupSheet.Choice? = null
        setContent { TenshuTheme { SetupSheetScreen(sheet, onSkip = { skipped++ }, onContinue = { continued = it }) } }

        onNodeWithTag(SETUP_CONTINUE_TAG).performClick()

        assertEquals(1, skipped)
        assertEquals(null, continued)
    }

    /** *Videos too* turns *Back up* on, and Continue carries the whole choice. */
    @Test
    fun continueCarriesTheChoice() = runComposeUiTest {
        var continued: SetupSheet.Choice? = null
        setContent { TenshuTheme { SetupSheetScreen(sheet, onSkip = {}, onContinue = { continued = it }, offersMobileData = true) } }

        onNodeWithTag(SETUP_VIDEOS_TAG).performClick()
        onNodeWithTag(SETUP_BACKUP_TAG).assertIsOn()
        onNodeWithTag(setupRowTag(Feature.PEOPLE)).performClick()
        onNodeWithTag(SETUP_CONTINUE_TAG).performClick()

        val choice = continued!!
        assertTrue(choice.backUp && choice.videos)
        assertEquals(setOf(Feature.PEOPLE), choice.features)
        assertEquals(false, choice.allowsCellular)
    }

    /** No mobile-data row where it is not offered (desktop). */
    @Test
    fun noMobileDataRowOnADesktop() = runComposeUiTest {
        setContent { TenshuTheme { SetupSheetScreen(sheet, onSkip = {}, onContinue = {}, offersMobileData = false) } }
        onNodeWithTag(SETUP_MOBILE_TAG).assertDoesNotExist()
    }

    // ---- OB-D8: the *Places* page ----

    private val withPlaces = sheet.copy(
        places = SetupSheet.Places(
            toDownload = listOf(SetupSheet.MapRegion("de-by", "Bavaria", 340_000_000), SetupSheet.MapRegion("pt", "Portugal", 860_000_000)),
            mapsReady = false,
            mapOnline = false,
            searchOnline = false,
        ),
    )

    /** Page 1 says *Next*, and mobile data and the total wait for the last page (§13.2). */
    @Test
    fun aPlacesPageMovesMobileDataAndTheTotalToTheLastPage() = runComposeUiTest {
        setContent { TenshuTheme { SetupSheetScreen(withPlaces, onSkip = {}, onContinue = {}, offersMobileData = true) } }

        onNodeWithTag(SETUP_CONTINUE_TAG).assertDoesNotExist()
        onNodeWithTag(SETUP_MOBILE_TAG).assertDoesNotExist()
        onNodeWithTag(setupRowTag(Feature.SEARCH)).performClick()
        onNodeWithTag(SETUP_NEXT_TAG).performClick()

        onNodeWithTag(SETUP_MAPS_TAG).assertIsOff()
        onNodeWithTag(SETUP_ONLINE_TAG).assertIsOff()
        onNodeWithText("Bavaria, Portugal · 1200 MB").assertExists()
        onNodeWithTag(SETUP_TOTAL_TAG).assertTextEquals("380 MB to download, waits for Wi-Fi")
        onNodeWithTag(SETUP_MAPS_TAG).performClick()
        onNodeWithTag(SETUP_TOTAL_TAG).assertTextEquals("1580 MB to download, waits for Wi-Fi")
    }

    /** *Done* carries both pages as one answer; *Back* keeps what page 1 had. */
    @Test
    fun doneCarriesBothPagesAndBackKeepsPage1() = runComposeUiTest {
        var continued: SetupSheet.Choice? = null
        setContent { TenshuTheme { SetupSheetScreen(withPlaces, onSkip = {}, onContinue = { continued = it }, offersMobileData = true) } }

        onNodeWithTag(setupRowTag(Feature.PEOPLE)).performClick()
        onNodeWithTag(SETUP_NEXT_TAG).performClick()
        onNodeWithTag(SETUP_ONLINE_TAG).performClick()
        onNodeWithTag(SETUP_BACK_TAG).performClick()
        onNodeWithTag(setupRowTag(Feature.PEOPLE)).assertIsOn()
        onNodeWithTag(SETUP_NEXT_TAG).performClick()
        onNodeWithTag(SETUP_ONLINE_TAG).assertIsOn()
        onNodeWithTag(SETUP_CONTINUE_TAG).performClick()

        val choice = continued!!
        assertEquals(setOf(Feature.PEOPLE), choice.features)
        assertTrue(choice.mapOnline)
        assertEquals(false, choice.downloadMaps)
    }

    /** A switch already on here is drawn on and fixed, as on page 1 (OB-D9). */
    @Test
    fun anOnlineMapAlreadyOnIsReady() = runComposeUiTest {
        val ready = withPlaces.copy(places = withPlaces.places!!.copy(toDownload = emptyList(), mapsReady = true, mapOnline = true))
        setContent { TenshuTheme { SetupSheetScreen(ready, onSkip = {}, onContinue = {}, offersMobileData = true) } }

        onNodeWithTag(SETUP_NEXT_TAG).performClick()
        onNodeWithTag(SETUP_MAPS_TAG).assertIsOn().assertIsNotEnabled()
        onNodeWithTag(SETUP_ONLINE_TAG).assertIsOn().assertIsNotEnabled()
    }

    /** A first page with nothing to answer is skipped: the sheet opens on Places, with Skip. */
    @Test
    fun aFirstPageWithNothingToAnswerOpensOnPlaces() = runComposeUiTest {
        val onlyPlaces = withPlaces.copy(rows = listOf(SetupSheet.Row(Feature.WORDS, Status.READY, emptyMap())), backup = null)
        var skipped = 0
        setContent { TenshuTheme { SetupSheetScreen(onlyPlaces, onSkip = { skipped++ }, onContinue = {}, offersMobileData = false) } }

        onNodeWithTag(SETUP_ONLINE_TAG).assertIsOff()
        onNodeWithTag(SETUP_BACK_TAG).assertDoesNotExist()
        onNodeWithTag(SETUP_SKIP_TAG).performClick()
        assertEquals(1, skipped)
    }

    // ---- §19: *Find places by name online*, the Places page's third row ----

    /** The row starts off, says what it sends, and *Done* carries it alone. */
    @Test
    fun theSearchOnlineRowStartsOff_andDoneCarriesIt() = runComposeUiTest {
        var continued: SetupSheet.Choice? = null
        setContent { TenshuTheme { SetupSheetScreen(withPlaces, onSkip = {}, onContinue = { continued = it }, offersMobileData = false) } }

        onNodeWithTag(SETUP_NEXT_TAG).performClick()
        onNodeWithTag(SETUP_SEARCH_ONLINE_TAG).assertIsOff()
        onNodeWithText("Find places by name online").assertExists()
        onNodeWithText("Sends what you type, never where your photos were taken.").assertExists()
        onNodeWithTag(SETUP_SEARCH_ONLINE_TAG).performClick()
        onNodeWithTag(SETUP_CONTINUE_TAG).performClick()

        val choice = continued!!
        assertTrue(choice.searchOnline)
        assertEquals(false, choice.mapOnline)
        assertEquals(false, choice.downloadMaps)
    }

    /** A search switch already on here is drawn on and fixed (OB-D9). */
    @Test
    fun aSearchSwitchAlreadyOnIsReady() = runComposeUiTest {
        val ready = withPlaces.copy(places = withPlaces.places!!.copy(searchOnline = true))
        setContent { TenshuTheme { SetupSheetScreen(ready, onSkip = {}, onContinue = {}, offersMobileData = false) } }

        onNodeWithTag(SETUP_NEXT_TAG).performClick()
        onNodeWithTag(SETUP_SEARCH_ONLINE_TAG).assertIsOn().assertIsNotEnabled()
        onNodeWithTag(SETUP_ONLINE_TAG).assertIsOff()
    }

    // ---- §21, AP-2: *Apple Maps* on the Places page, macOS ----

    private val withAppleMaps = withPlaces.copy(places = withPlaces.places!!.copy(appleMaps = false, appleMapsHere = true))

    /**
     * ⚠⚠ AP-D1: the row starts chosen (the sheet's starting answer, [SetupSheet.firstChoice]), every other
     * row off, and *Done* without touching it carries the yes.
     */
    @Test
    fun appleMapsStartsChosen_andDoneCarriesTheYes() = runComposeUiTest {
        var continued: SetupSheet.Choice? = null
        setContent { TenshuTheme { SetupSheetScreen(withAppleMaps, onSkip = {}, onContinue = { continued = it }, offersMobileData = false) } }

        onNodeWithTag(SETUP_NEXT_TAG).performClick()
        onNodeWithTag(SETUP_APPLE_MAPS_TAG).assertIsOn()
        onNodeWithText("Show the map with Apple Maps").assertExists()
        onNodeWithTag(SETUP_ONLINE_TAG).assertIsOff()
        onNodeWithTag(SETUP_MAPS_TAG).assertIsOff()
        onNodeWithTag(SETUP_SEARCH_ONLINE_TAG).assertIsOff()
        onNodeWithTag(SETUP_CONTINUE_TAG).performClick()

        val choice = continued!!
        assertTrue(choice.appleMaps)
        assertEquals(false, choice.mapOnline)
        assertEquals(emptySet(), choice.features)
    }

    /** Unticked, *Done* with nothing else on is Skip: nothing is written (absence is no). */
    @Test
    fun appleMapsUnticked_doneWithNothingElseIsSkip() = runComposeUiTest {
        var skipped = 0
        var continued: SetupSheet.Choice? = null
        setContent { TenshuTheme { SetupSheetScreen(withAppleMaps, onSkip = { skipped++ }, onContinue = { continued = it }, offersMobileData = false) } }

        onNodeWithTag(SETUP_NEXT_TAG).performClick()
        onNodeWithTag(SETUP_APPLE_MAPS_TAG).performClick()
        onNodeWithTag(SETUP_APPLE_MAPS_TAG).assertIsOff()
        onNodeWithTag(SETUP_CONTINUE_TAG).performClick()

        assertEquals(1, skipped)
        assertEquals(null, continued)
    }

    /** *Skip* on page 1 answers nothing, the pre-selection included. */
    @Test
    fun skipNeverCarriesThePreSelection() = runComposeUiTest {
        var skipped = 0
        var continued: SetupSheet.Choice? = null
        setContent { TenshuTheme { SetupSheetScreen(withAppleMaps, onSkip = { skipped++ }, onContinue = { continued = it }, offersMobileData = false) } }

        onNodeWithTag(SETUP_SKIP_TAG).performClick()
        assertEquals(1, skipped)
        assertEquals(null, continued)
    }

    /** Already on here: drawn on and fixed (OB-D9), and *Done* asks nothing more of it. */
    @Test
    fun appleMapsAlreadyOnIsReady() = runComposeUiTest {
        val on = withAppleMaps.copy(places = withAppleMaps.places!!.copy(appleMaps = true))
        setContent { TenshuTheme { SetupSheetScreen(on, onSkip = {}, onContinue = {}, offersMobileData = false) } }

        onNodeWithTag(SETUP_NEXT_TAG).performClick()
        onNodeWithTag(SETUP_APPLE_MAPS_TAG).assertIsOn().assertIsNotEnabled()
    }

    /** Where it is not offered (Windows, Linux, Android) there is no row, and nothing starts chosen. */
    @Test
    fun noAppleMapsRowWhereItIsNotOffered() = runComposeUiTest {
        var continued: SetupSheet.Choice? = null
        setContent { TenshuTheme { SetupSheetScreen(withPlaces, onSkip = {}, onContinue = { continued = it }, offersMobileData = false) } }

        onNodeWithTag(SETUP_NEXT_TAG).performClick()
        onNodeWithTag(SETUP_APPLE_MAPS_TAG).assertDoesNotExist()
        onNodeWithTag(SETUP_ONLINE_TAG).performClick()
        onNodeWithTag(SETUP_CONTINUE_TAG).performClick()
        assertEquals(false, continued!!.appleMaps)
    }

    /**
     * ⚠⚠ The sheet is read again while it is open (focus, a region synced, a model landed). Unticked
     * *Apple Maps* stays unticked through that, the page stays put, and *Done* writes no yes.
     */
    @Test
    fun aSheetReadAgainKeepsTheUsersAnswers_appleMapsStaysUnticked() = runComposeUiTest {
        var shown by mutableStateOf(withAppleMaps)
        var continued: SetupSheet.Choice? = null
        setContent { TenshuTheme { SetupSheetScreen(shown, onSkip = {}, onContinue = { continued = it }, offersMobileData = false) } }

        onNodeWithTag(setupRowTag(Feature.PEOPLE)).performClick()
        onNodeWithTag(SETUP_NEXT_TAG).performClick()
        onNodeWithTag(SETUP_APPLE_MAPS_TAG).performClick()
        onNodeWithTag(SETUP_APPLE_MAPS_TAG).assertIsOff()

        // A region synced: the page is read again with one more map to download.
        shown = withAppleMaps.copy(
            places = withAppleMaps.places!!.copy(
                toDownload = withAppleMaps.places!!.toDownload + SetupSheet.MapRegion("it-toscana", "Tuscany", 210_000_000),
            ),
        )
        waitForIdle()
        onNodeWithTag(SETUP_APPLE_MAPS_TAG).assertIsOff()
        onNodeWithTag(SETUP_CONTINUE_TAG).performClick()

        val choice = continued!!
        assertEquals(false, choice.appleMaps)
        assertEquals(setOf(Feature.PEOPLE), choice.features)
    }

    /** A *Places* page that only appears on a later read still starts on Apple Maps (AP-D1). */
    @Test
    fun aPlacesPageThatAppearsLaterStartsOnAppleMaps() = runComposeUiTest {
        var shown by mutableStateOf(sheet)
        var continued: SetupSheet.Choice? = null
        setContent { TenshuTheme { SetupSheetScreen(shown, onSkip = {}, onContinue = { continued = it }, offersMobileData = false) } }

        shown = withAppleMaps
        waitForIdle()
        onNodeWithTag(SETUP_NEXT_TAG).performClick()
        onNodeWithTag(SETUP_APPLE_MAPS_TAG).assertIsOn()
        onNodeWithTag(SETUP_CONTINUE_TAG).performClick()
        assertTrue(continued!!.appleMaps)
    }

    /** ⚠⚠ Android recreates the activity when the phone is turned: the ticks and the page survive it. */
    @Test
    fun theTicksAndThePageSurviveARecreatedScreen() = runComposeUiTest {
        val withPlaces = sheet.copy(
            places = SetupSheet.Places(toDownload = emptyList(), mapsReady = true, mapOnline = false, searchOnline = false),
        )
        var shown by mutableStateOf(true)
        setContent {
            val saved = rememberSaveableStateHolder()
            TenshuTheme { if (shown) saved.SaveableStateProvider("sheet") { SetupSheetScreen(withPlaces, onSkip = {}, onContinue = {}) } }
        }
        onNodeWithTag(setupRowTag(Feature.SEARCH)).performClick()
        onNodeWithTag(SETUP_NEXT_TAG).performClick()

        shown = false
        waitForIdle()
        shown = true
        waitForIdle()

        onNodeWithTag(SETUP_BACK_TAG).performClick()
        onNodeWithTag(setupRowTag(Feature.SEARCH)).assertIsOn()
        onNodeWithTag(setupRowTag(Feature.PEOPLE)).assertIsOff()
    }

    @Test
    fun everyAnswerSurvivesTheSaver() {
        val all = SetupSheet.Choice(Feature.entries.toSet(), true, true, true, true, true, true, true)
        listOf(SetupSheet.Choice(), all, all.copy(videos = false, appleMaps = false, features = setOf(Feature.PETS))).forEach { choice ->
            val saved = with(ChoiceSaver) { SaverScope { true }.save(choice) }
            assertEquals(choice, ChoiceSaver.restore(saved!!))
        }
    }
}
