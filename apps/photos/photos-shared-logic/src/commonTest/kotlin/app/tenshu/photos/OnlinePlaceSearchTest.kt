package app.tenshu.photos

import app.tenshu.photos.data.MockPhotosRepository
import app.tenshu.photos.model.CountryTable
import app.tenshu.photos.model.OnlinePlace
import app.tenshu.photos.model.OnlinePlaceLookup
import app.tenshu.photos.model.OnlinePlaceStatus
import app.tenshu.photos.model.Photo
import app.tenshu.photos.model.PhotoHitSource
import app.tenshu.photos.model.PhotoPlace
import app.tenshu.photos.model.onlinePlaceAreas
import app.tenshu.photos.model.rankOnlinePlaces
import app.tenshu.photos.settings.PlaceSearchOnlineSettings
import app.tenshu.photos.ui.screens.search.PhotoSearchCopy
import app.tenshu.photos.ui.screens.search.PhotoSearchLayout.Body
import app.tenshu.photos.ui.screens.search.PhotoSearchViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.tenshu.viewmodel.test.OwnedViewModels
import org.tenshu.viewmodel.test.vmTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** *Find places by name online* in search (`photos-feature-onboarding.md` §19). */
class OnlinePlaceSearchTest {

    private val dispatcher = StandardTestDispatcher()

    @BeforeTest fun setUp() {
        Dispatchers.setMain(dispatcher)
        CountryTable.Bundled.loadNow()
    }

    @AfterTest fun tearDown() = Dispatchers.resetMain()

    private fun photo(name: String, i: Int, lat: Double, lng: Double) = Photo(
        "/Backup/Phone/$name", 10_000L - i, isVideo = false, contentId = "c$name",
        latE7 = (lat * 1e7).toLong(), lngE7 = (lng * 1e7).toLong(),
    )

    private val lisbon1 = photo("IMG_1.jpg", 0, 38.7223, -9.1393)
    private val lisbon2 = photo("IMG_2.jpg", 1, 38.7100, -9.1300)
    private val paris = photo("IMG_3.jpg", 2, 48.8566, 2.3522)
    private val parisTexas = photo("IMG_4.jpg", 3, 33.6609, -95.5555)
    private val munich = photo("IMG_5.jpg", 4, 48.1374, 11.5755)
    private val library = listOf(lisbon1, lisbon2, paris, parisTexas, munich)

    /** One of the user's places, far from every name asked below: "no such place", not "no places". */
    private val home = PhotoPlace("p1", "Home", "München", 481_374_000, 115_755_000)

    private fun place(name: String, kind: String, code: String, country: String, lat: Double, lng: Double, r: Double = 0.1) =
        OnlinePlace(name, kind, code, country, lat - r, lng - r, lat + r, lng + r)

    private val lisbonPt = place("Lisbon", "city", "PT", "Portugal", 38.72, -9.14)
    private val parisFr = place("Paris", "city", "FR", "France", 48.8566, 2.3522)
    private val parisTx = place("Paris", "city", "US", "United States", 33.6609, -95.5555)
    private val parisKy = place("Paris", "city", "US", "United States", 38.2098, -84.2530)
    private val rueDeParis = place("Rue de Paris", "street", "FR", "France", 48.8566, 2.3522, r = 0.01)

    private class FakeLookup(var answer: List<OnlinePlace>?) : OnlinePlaceLookup {
        val asked = mutableListOf<Pair<String, String>>()
        override suspend fun lookUp(words: String, language: String): List<OnlinePlace>? {
            asked += words to language
            return answer
        }
    }

    private class FakeSwitch(var on: Boolean?) : PlaceSearchOnlineSettings {
        var writes = 0
        override fun observe(): Flow<Boolean> = flowOf(on == true)
        override suspend fun readOrNull(): Boolean? = on
        override suspend fun set(on: Boolean): Boolean {
            writes++
            this.on = on
            return true
        }
    }

    private fun TestScope.vm(
        vms: OwnedViewModels,
        lookup: FakeLookup?,
        switch: FakeSwitch?,
        repo: MockPhotosRepository = MockPhotosRepository(library, places = listOf(home)),
        language: String = "en",
        country: String? = null,
    ) = vms.own(
        PhotoSearchViewModel(
            repo,
            onlinePlaces = lookup,
            searchOnline = switch,
            language = { language },
            deviceCountry = { country },
        ),
    )

    private fun TestScope.type(vm: PhotoSearchViewModel, text: String) {
        vm.onQueryChanged(text)
        testScheduler.advanceUntilIdle()
    }

    private fun TestScope.submit(vm: PhotoSearchViewModel) {
        vm.submit()
        testScheduler.advanceUntilIdle()
    }

    // ── when it asks ────────────────────────────────────────────────────────────────────────────

    @Test
    fun askedOnlyOnSubmit_whenNeitherThePlacesNorTheCountriesKnewTheName() = vmTest(dispatcher) { vms ->
        val lookup = FakeLookup(listOf(lisbonPt))
        val vm = vm(vms, lookup, FakeSwitch(true))

        type(vm, "in Lisbon")
        assertEquals(emptyList(), lookup.asked, "typing alone sends nothing")
        assertTrue(vm.state.value.canLookUpOnline)

        submit(vm)
        assertEquals(listOf("Lisbon" to "en"), lookup.asked)
        val state = vm.state.value
        assertEquals(listOf(lisbon1.path, lisbon2.path), state.hits.map { it.photo.path })
        assertTrue(state.hits.all { it.sources == setOf(PhotoHitSource.ONLINE_PLACE) && it.matchedOnlinePlace == "Lisbon, Portugal" })
        assertEquals(OnlinePlaceStatus.Matched("Lisbon", "Portugal"), state.onlineStatus)
        assertTrue("In Lisbon, Portugal (looked up online)." in state.layout.notes)
        assertFalse(state.layout.lookUpOnline, "answered: no offer")
        assertEquals("in Lisbon, Portugal (online)", PhotoSearchCopy.badge(state.hits.first()))
    }

    @Test
    fun aPhotosOnlyUserWithNoPlacesIsLookedUpToo() = vmTest(dispatcher) { vms ->
        val lookup = FakeLookup(listOf(lisbonPt))
        val vm = vm(vms, lookup, FakeSwitch(true), repo = MockPhotosRepository(library))
        type(vm, "in Lisbon")
        submit(vm)
        assertEquals(1, lookup.asked.size)
        assertEquals(2, vm.state.value.hits.size)
    }

    /** ⚠⚠ Off is off: nothing is sent, and the offer stays. */
    @Test
    fun neverAskedWithTheSwitchOff_orUnknown() = vmTest(dispatcher) { vms ->
        for (state in listOf(false, null)) {
            val lookup = FakeLookup(listOf(lisbonPt))
            val vm = vm(vms, lookup, FakeSwitch(state))
            type(vm, "in Lisbon")
            submit(vm)
            assertEquals(emptyList(), lookup.asked, "switch $state")
            assertNull(vm.state.value.onlineStatus)
            assertTrue(vm.state.value.layout.lookUpOnline, "the offer stays")
            assertEquals(
                Body.Empty(PhotoSearchCopy.placeAnswer(vm.state.value.placeStatus, vm.state.value.countryStatus)!!),
                vm.state.value.layout.body,
            )
        }
    }

    @Test
    fun aNameKnownOffline_isNeverLookedUp() = vmTest(dispatcher) { vms ->
        val lookup = FakeLookup(listOf(lisbonPt))
        val vm = vm(vms, lookup, FakeSwitch(true))
        type(vm, "in Portugal")
        submit(vm)
        type(vm, "in Home")
        submit(vm)
        assertEquals(emptyList(), lookup.asked)
        assertFalse(vm.state.value.canLookUpOnline)
    }

    /** Where Photos cannot reach the geocoder (iOS): nothing asked, nothing offered. */
    @Test
    fun unboundNeitherAsksNorOffers() = vmTest(dispatcher) { vms ->
        val vm = vm(vms, lookup = null, switch = null)
        type(vm, "in Lisbon")
        submit(vm)
        assertFalse(vm.state.value.canLookUpOnline)
        assertFalse(vm.state.value.layout.lookUpOnline)
        assertNull(vm.state.value.onlineStatus)
    }

    @Test
    fun typingNeverSends_onlyTheSubmittedQueryDoes() = vmTest(dispatcher) { vms ->
        val lookup = FakeLookup(listOf(lisbonPt))
        val vm = vm(vms, lookup, FakeSwitch(true))
        for (text in listOf("in Li", "in Lis", "in Lisb", "in Lisbo", "in Lisbon")) type(vm, text)
        assertEquals(emptyList(), lookup.asked)
        submit(vm)
        type(vm, "in Lisbon Portugal")
        assertEquals(listOf("Lisbon" to "en"), lookup.asked, "a submit is for its own query only")
    }

    /** ⚠⚠ Only the place words leave: never the anchor, never the rest of the query. */
    @Test
    fun onlyThePlaceWordsAreSent_inTheDevicesLanguage() = vmTest(dispatcher) { vms ->
        val lookup = FakeLookup(emptyList())
        val vm = vm(vms, lookup, FakeSwitch(true), language = "pt")
        type(vm, "near São Paulo")
        submit(vm)
        assertEquals(listOf("São Paulo" to "pt"), lookup.asked)
    }

    /** A bare word may be a file name or a tag: looked up only when nothing else found anything. */
    @Test
    fun aBareWordIsLookedUpOnlyOverAnEmptyAnswer() = vmTest(dispatcher) { vms ->
        val named = photo("Lisbon_trip.jpg", 9, 0.5, 0.5)
        val lookup = FakeLookup(listOf(lisbonPt))
        val vm = vm(vms, lookup, FakeSwitch(true), repo = MockPhotosRepository(library + named, places = listOf(home)))
        type(vm, "Lisbon")
        submit(vm)
        assertEquals(emptyList(), lookup.asked, "the name source found it")

        type(vm, "Lisboa")
        submit(vm)
        assertEquals(listOf("Lisboa" to "en"), lookup.asked)
    }

    /** §19.2: once per distinct query per run. */
    @Test
    fun aQueryLookedUpOnceIsNeverSentAgain() = vmTest(dispatcher) { vms ->
        val lookup = FakeLookup(listOf(lisbonPt))
        val vm = vm(vms, lookup, FakeSwitch(true))
        type(vm, "in Lisbon")
        submit(vm)
        type(vm, "")
        type(vm, "at lisbon")
        submit(vm)
        vm.refresh()
        testScheduler.advanceUntilIdle()
        vm.retry()
        testScheduler.advanceUntilIdle()
        submit(vm)
        assertEquals(listOf("Lisbon" to "en"), lookup.asked)
        assertEquals(2, vm.state.value.hits.size)
    }

    @Test
    fun aFailedLookup_couldNotLook_andIsAskedAgainOnRetry() = vmTest(dispatcher) { vms ->
        val lookup = FakeLookup(null)
        val vm = vm(vms, lookup, FakeSwitch(true))
        type(vm, "in Lisbon")
        submit(vm)
        assertTrue(PhotoHitSource.ONLINE_PLACE in vm.state.value.couldNotLook)
        assertNull(vm.state.value.onlineStatus)
        assertTrue(vm.state.value.layout.body is Body.CouldNotLook)

        lookup.answer = listOf(lisbonPt)
        vm.retry()
        testScheduler.advanceUntilIdle()
        assertEquals(2, lookup.asked.size, "a failure is not cached")
        assertEquals(OnlinePlaceStatus.Matched("Lisbon", "Portugal"), vm.state.value.onlineStatus)
    }

    // ── choosing ────────────────────────────────────────────────────────────────────────────────

    /** §19.4: photos first, then a city over a street, then this device's country; the rest are chips. */
    @Test
    fun theBestCandidateWithPhotosIsShown_theOthersWithPhotosAreChips() = vmTest(dispatcher) { vms ->
        val lookup = FakeLookup(listOf(parisKy, parisTx, rueDeParis, parisFr))
        val vm = vm(vms, lookup, FakeSwitch(true), country = "FR")
        type(vm, "in Paris")
        submit(vm)
        val state = vm.state.value
        assertEquals(OnlinePlaceStatus.Matched("Paris", "France", alternatives = listOf(parisTx, rueDeParis)), state.onlineStatus)
        assertEquals(listOf(paris.path), state.hits.map { it.photo.path })
        assertEquals(listOf(parisTx, rueDeParis), state.layout.onlineChoices, "Paris, Kentucky has no photos: no chip")
    }

    @Test
    fun aCandidateWithPhotosWinsOverTheDevicesCountry() = vmTest(dispatcher) { vms ->
        val lookup = FakeLookup(listOf(parisKy, parisFr))
        val vm = vm(vms, lookup, FakeSwitch(true), country = "US")
        type(vm, "in Paris")
        submit(vm)
        assertEquals(OnlinePlaceStatus.Matched("Paris", "France"), vm.state.value.onlineStatus)
    }

    @Test
    fun theRankingBeforeAnyRead() {
        assertEquals(listOf(parisFr, parisTx, rueDeParis), rankOnlinePlaces(listOf(rueDeParis, parisTx, parisFr), "fr"))
        assertEquals(listOf(parisTx, parisFr, rueDeParis), rankOnlinePlaces(listOf(rueDeParis, parisTx, parisFr), null))
    }

    @Test
    fun aChipReadsThatPlace_andSendsNothing() = vmTest(dispatcher) { vms ->
        val lookup = FakeLookup(listOf(parisTx, parisFr))
        val vm = vm(vms, lookup, FakeSwitch(true), country = "FR")
        type(vm, "in Paris")
        submit(vm)
        vm.pickOnlinePlace(parisTx)
        testScheduler.advanceUntilIdle()
        val state = vm.state.value
        assertEquals(listOf(parisTexas.path), state.hits.map { it.photo.path })
        assertEquals(OnlinePlaceStatus.Matched("Paris", "United States", alternatives = listOf(parisFr)), state.onlineStatus)
        assertEquals("in Paris, United States (online)", PhotoSearchCopy.badge(state.hits.single()))
        assertEquals(1, lookup.asked.size)
    }

    @Test
    fun aPlaceWithNoPhotos_isSaid() = vmTest(dispatcher) { vms ->
        val lookup = FakeLookup(listOf(parisKy))
        val vm = vm(vms, lookup, FakeSwitch(true))
        type(vm, "in Paris")
        submit(vm)
        assertEquals(OnlinePlaceStatus.NoPhotosThere("Paris", "United States"), vm.state.value.onlineStatus)
        assertEquals(Body.Empty("Paris, United States: no photos taken there."), vm.state.value.layout.body)
        assertTrue("No place or country called \"Paris\"." in vm.state.value.layout.notes)
    }

    @Test
    fun nothingFound_isSaid() = vmTest(dispatcher) { vms ->
        val vm = vm(vms, FakeLookup(emptyList()), FakeSwitch(true))
        type(vm, "in Atlantis")
        submit(vm)
        assertEquals(OnlinePlaceStatus.NotFound("Atlantis"), vm.state.value.onlineStatus)
        assertEquals(Body.Empty("Nothing called \"Atlantis\" found online."), vm.state.value.layout.body)
        assertFalse(vm.state.value.layout.lookUpOnline)
    }

    @Test
    fun aFailedPhotoRead_couldNotLook() = vmTest(dispatcher) { vms ->
        val repo = MockPhotosRepository(library, places = listOf(home)).apply { boxPhotosFail = true }
        val vm = vm(vms, FakeLookup(listOf(lisbonPt)), FakeSwitch(true), repo = repo)
        type(vm, "in Lisbon")
        submit(vm)
        assertTrue(PhotoHitSource.ONLINE_PLACE in vm.state.value.couldNotLook)
        assertTrue(PhotoSearchCopy.ONLINE_FAILED in PhotoSearchCopy.missed(vm.state.value.couldNotLook))
    }

    // ── the offer ───────────────────────────────────────────────────────────────────────────────

    /** *Look it up online*: the user's yes to the switch, then the search again, online. */
    @Test
    fun theOfferTurnsTheSwitchOn_andRunsTheSearchAgain() = vmTest(dispatcher) { vms ->
        val lookup = FakeLookup(listOf(lisbonPt))
        val switch = FakeSwitch(false)
        val vm = vm(vms, lookup, switch)
        type(vm, "in Lisbon")
        assertTrue(vm.state.value.layout.lookUpOnline)

        vm.lookUpOnline()
        testScheduler.advanceUntilIdle()

        assertEquals(true, switch.on)
        assertEquals(1, switch.writes)
        assertEquals(listOf("Lisbon" to "en"), lookup.asked)
        assertEquals(OnlinePlaceStatus.Matched("Lisbon", "Portugal"), vm.state.value.onlineStatus)
        assertFalse(vm.state.value.searching)
    }

    /** With the switch already on, the offer only asks: nothing is written. */
    @Test
    fun theOfferWithTheSwitchOn_writesNothing() = vmTest(dispatcher) { vms ->
        val lookup = FakeLookup(listOf(lisbonPt))
        val switch = FakeSwitch(true)
        val vm = vm(vms, lookup, switch)
        type(vm, "in Lisbon")
        vm.lookUpOnline()
        testScheduler.advanceUntilIdle()
        assertEquals(0, switch.writes)
        assertEquals(1, lookup.asked.size)
    }

    // ── the pieces ──────────────────────────────────────────────────────────────────────────────

    /** The read is the candidate's box, half-open; a box across the antimeridian is two. */
    @Test
    fun theAreasAreTheCandidatesBox() = vmTest(dispatcher) { vms ->
        val repo = MockPhotosRepository(library, places = listOf(home))
        val vm = vm(vms, FakeLookup(listOf(lisbonPt)), FakeSwitch(true), repo = repo)
        type(vm, "in Lisbon")
        submit(vm)
        assertEquals(listOf(onlinePlaceAreas(lisbonPt) to PhotoSearchViewModel.ONLINE_PLACE_LIMIT), repo.boxReads)

        val fiji = OnlinePlace("Fiji", "country", "FJ", "Fiji", -21.0, 177.0, -12.0, -178.0)
        val areas = onlinePlaceAreas(fiji)
        assertEquals(2, areas.size)
        assertTrue(Photo("/a", 1, false, contentId = "a", latE7 = -170_000_000, lngE7 = 1_790_000_000) in areas[0])
        assertTrue(Photo("/b", 1, false, contentId = "b", latE7 = -170_000_000, lngE7 = -1_790_000_000) in areas[1])
    }

    @Test
    fun theCopyHasNoEmDashes() {
        val lines = listOf(
            PhotoSearchCopy.ONLINE_FAILED,
            PhotoSearchCopy.LOOK_UP_ONLINE,
            PhotoSearchCopy.foundOnline("Lisbon", "Portugal"),
            PhotoSearchCopy.noPhotosThere("Lisbon", "Portugal"),
            PhotoSearchCopy.notFoundOnline("Lisbon"),
        )
        assertTrue(lines.none { '—' in it })
    }

    // ── what leaves (review) ────────────────────────────────────────────────────────────────────

    /** ⚠⚠ Only the place name leaves: never the words around it ("dog", "with Anna"). */
    @Test
    fun onlyThePlaceNameOfAQueryIsSent() = vmTest(dispatcher) { vms ->
        val lookup = FakeLookup(listOf(lisbonPt))
        val vm = vm(vms, lookup, FakeSwitch(true))
        type(vm, "dog in Lisbon with Anna")
        submit(vm)
        assertEquals(listOf("Lisbon" to "en"), lookup.asked)
    }

    @Test
    fun theWordsThatMayLeaveAreThePlaceNameAlone() {
        fun words(q: String) = app.tenshu.photos.model.placeQuery(q)?.let { app.tenshu.photos.model.onlinePlaceWords(it) }
        assertEquals("Lisbon", words("in Lisbon"))
        assertEquals("Lisbon", words("photos in Lisbon"))
        assertEquals("Lisbon", words("in Lisbon with Anna"))
        assertEquals("Rio de Janeiro", words("near Rio de Janeiro"))
        assertEquals("New York", words("New York"))
        assertNull(words("trip with Anna to Lisbon"), "a description with no anchor is not a name")
        assertNull(words("the long walk by the old harbour"), "more than three words is not a name")
        assertNull(words("in"), "an anchor alone")
    }

    /** Control refusing (or not reaching the host) is could-not-look: never "nothing found", never kept. */
    @Test
    fun aFailedLookupIsNotNothingFoundAndIsAskedAgain() = vmTest(dispatcher) { vms ->
        val lookup = FakeLookup(null)
        val vm = vm(vms, lookup, FakeSwitch(true))
        type(vm, "in Lisbon")
        submit(vm)
        assertTrue(PhotoHitSource.ONLINE_PLACE in vm.state.value.couldNotLook)
        assertNull(vm.state.value.onlineStatus)
        lookup.answer = listOf(lisbonPt)
        submit(vm)
        assertEquals(2, lookup.asked.size)
        assertEquals(OnlinePlaceStatus.Matched("Lisbon", "Portugal"), vm.state.value.onlineStatus)
    }
}

