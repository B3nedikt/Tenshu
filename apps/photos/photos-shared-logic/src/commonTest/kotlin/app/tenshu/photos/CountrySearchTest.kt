package app.tenshu.photos

import app.tenshu.photos.data.MockPhotosRepository
import app.tenshu.photos.model.CountrySearchStatus
import app.tenshu.photos.model.CountryTable
import app.tenshu.photos.model.Photo
import app.tenshu.photos.model.PhotoHit
import app.tenshu.photos.model.PhotoHitSource
import app.tenshu.photos.model.PhotoPlace
import app.tenshu.photos.model.PlaceSearchStatus
import app.tenshu.photos.model.countriesNamed
import app.tenshu.photos.model.countryAreas
import app.tenshu.photos.model.placeQuery
import app.tenshu.photos.ui.screens.search.PhotoSearchCopy
import app.tenshu.photos.ui.screens.search.PhotoSearchLayout.Body
import app.tenshu.photos.ui.screens.search.PhotoSearchUiState
import app.tenshu.photos.ui.screens.search.PhotoSearchViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.tenshu.country.CountryCode
import org.tenshu.country.CountryLookup
import org.tenshu.viewmodel.test.vmTest
import kotlin.coroutines.CoroutineContext
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Search by country, offline (`photos-places-map.md` PS-2, §3.2.6). */
class CountrySearchTest {

    private val dispatcher = StandardTestDispatcher()

    private val lookup: CountryLookup = CountryTable.Bundled.loadNow()

    @BeforeTest fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest fun tearDown() = Dispatchers.resetMain()

    private fun photo(name: String, i: Int = 0, lat: Double? = null, lng: Double? = null) = Photo(
        "/Backup/Phone/$name", 10_000L - i, isVideo = false, contentId = "c$name",
        latE7 = lat?.let { (it * 1e7).toLong() },
        lngE7 = lng?.let { (it * 1e7).toLong() },
    )

    private val lisbon = photo("lisbon.jpg", 0, 38.7223, -9.1393)
    private val porto = photo("porto.jpg", 1, 41.1496, -8.6110)
    private val funchal = photo("funchal.jpg", 2, 32.6669, -16.9241)
    private val madrid = photo("madrid.jpg", 3, 40.4168, -3.7038)
    private val noWhere = photo("no-gps.jpg", 4)
    private val atSea = photo("atlantic.jpg", 5, 40.0, -30.0)
    private val library = listOf(lisbon, porto, funchal, madrid, noWhere, atSea)

    private suspend fun kotlinx.coroutines.test.TestScope.search(
        vms: org.tenshu.viewmodel.test.OwnedViewModels,
        repo: MockPhotosRepository,
        query: String,
    ): PhotoSearchUiState {
        val vm = vms.own(PhotoSearchViewModel(repo))
        vm.onQueryChanged(query)
        testScheduler.advanceUntilIdle()
        return vm.state.value
    }

    // ── the source ──────────────────────────────────────────────────────────────────────────────

    @Test
    fun aCountryFindsEveryPhotoTakenInIt_islandsIncluded_newestFirst() = vmTest(dispatcher) { vms ->
        val state = search(vms, MockPhotosRepository(library), "Portugal")
        assertEquals(listOf(lisbon.path, porto.path, funchal.path), state.hits.map { it.photo.path })
        assertTrue(state.hits.all { it.sources == setOf(PhotoHitSource.COUNTRY) && it.matchedCountry == "PT" })
        assertEquals(CountrySearchStatus.Matched(listOf("PT"), listOf("Portugal")), state.countryStatus)
        assertEquals("in Portugal", PhotoSearchCopy.badge(state.hits.first()))
    }

    /** "in Portugal" is the same question, and so is the name in another language. */
    @Test
    fun theAnchorAndOtherLanguagesAskTheSameQuestion() = vmTest(dispatcher) { vms ->
        val repo = MockPhotosRepository(library)
        for (query in listOf("in Portugal", "near portugal", "Spanien", "in España")) {
            val expected = if ("ortugal" in query) listOf(lisbon.path, porto.path, funchal.path) else listOf(madrid.path)
            assertEquals(expected, search(vms, repo, query).hits.map { it.photo.path }, query)
        }
    }

    /** The generator's aliases reach search (§3.2.6), and the badge names the state, never the alias. */
    @Test
    fun aliasesFindTheirCountry() = vmTest(dispatcher) { vms ->
        val london = photo("london.jpg", 0, 51.5074, -0.1278)
        val amsterdam = photo("amsterdam.jpg", 1, 52.3676, 4.9041)
        val kinshasa = photo("lubumbashi.jpg", 2, -11.6647, 27.4794)
        val pointeNoire = photo("pointe-noire.jpg", 3, -4.7792, 11.8636)
        val repo = MockPhotosRepository(listOf(london, amsterdam, kinshasa, pointeNoire))

        val england = search(vms, repo, "in England")
        assertEquals(listOf(london.path), england.hits.map { it.photo.path })
        assertEquals("in the United Kingdom", PhotoSearchCopy.badge(england.hits.single()))
        assertEquals("in the Netherlands", PhotoSearchCopy.badge(search(vms, repo, "Holland").hits.single()))
        // ⚠ "Congo" is both states.
        assertEquals(listOf(kinshasa.path, pointeNoire.path), search(vms, repo, "Congo").hits.map { it.photo.path })
    }

    /** ⚠ Whole names only: a name being typed reads no photo at all. */
    @Test
    fun aNameBeingTypedReadsNothing() = vmTest(dispatcher) { vms ->
        val repo = MockPhotosRepository(library)
        val state = search(vms, repo, "Portu")
        assertEquals(0, repo.countryReads, "no country named, no photo read")
        assertEquals(CountrySearchStatus.NoSuchCountry(placeQuery("Portu")!!), state.countryStatus)
        assertTrue(state.hits.isEmpty())
    }

    /** Ranked after the place (it says more about a photo), before a model's tag; one row per photo. */
    @Test
    fun aCountryRanksAfterThePlace_andBeforeATag() = vmTest(dispatcher) { vms ->
        val georgia = PhotoPlace("g", "Georgia", "Tbilisi", 417_151_000L, 448_271_000L)
        val tagged = photo("tagged.jpg", 0) // newest, but a model's tag only
        val country = photo("kutaisi.jpg", 1, 42.2679, 42.6946)
        val both = photo("tbilisi.jpg", 2, 41.7151, 44.8271)
        val repo = MockPhotosRepository(listOf(tagged, country, both), places = listOf(georgia)).apply {
            label(tagged.path, "Georgia")
            label(country.path, "Georgia")
        }
        val state = search(vms, repo, "Georgia")
        assertEquals(listOf(both.path, country.path, tagged.path), state.hits.map { it.photo.path })
        val byPath = state.hits.associateBy { it.photo.path }
        assertEquals(setOf(PhotoHitSource.PLACE, PhotoHitSource.COUNTRY), byPath.getValue(both.path).sources)
        assertEquals(PhotoHitSource.PLACE, byPath.getValue(both.path).primarySource)
        assertEquals(PhotoHitSource.COUNTRY, byPath.getValue(country.path).primarySource)
        assertEquals("GE", byPath.getValue(both.path).matchedCountry)
    }

    @Test
    fun theListSaysItWasCut_onlyPastTheLimit() = vmTest(dispatcher) { vms ->
        val limit = PhotoSearchViewModel.COUNTRY_LIMIT
        fun lib(n: Int) = (0 until n).map { photo("IMG_$it.jpg", it, 38.7223, -9.1393) }
        val exact = search(vms, MockPhotosRepository(lib(limit)), "Portugal")
        assertEquals(limit, exact.hits.size)
        assertFalse(exact.capped)
        val more = search(vms, MockPhotosRepository(lib(limit + 1)), "Portugal")
        assertEquals(limit, more.hits.size)
        assertTrue(more.capped)
        assertEquals(CountrySearchStatus.Matched(listOf("PT"), listOf("Portugal"), cut = true), more.countryStatus)
    }

    // ── loading the table ───────────────────────────────────────────────────────────────────────

    /** A dispatcher that counts what it was given, then hands it on. */
    private class Counting(private val inner: CoroutineDispatcher) : CoroutineDispatcher() {
        var dispatched = 0
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            dispatched++
            inner.dispatch(context, block)
        }
    }

    /** ⚠⚠ The table loads when search opens, on its own dispatcher, never on the first keystroke. */
    @Test
    fun theTableLoadsWhenSearchOpens_offTheMainDispatcher_once() = vmTest(dispatcher) { vms ->
        val lane = Counting(StandardTestDispatcher(testScheduler))
        var loads = 0
        val table = CountryTable(lane) { loads++; lookup }
        val vm = vms.own(PhotoSearchViewModel(MockPhotosRepository(library), countryTable = table))
        testScheduler.advanceUntilIdle()
        assertEquals(1, loads, "loaded with nothing typed")
        assertTrue(lane.dispatched > 0, "on the table's dispatcher, not the caller's")

        vm.onQueryChanged("Portugal")
        testScheduler.advanceUntilIdle()
        vm.onQueryChanged("Spain")
        testScheduler.advanceUntilIdle()
        assertEquals(1, loads, "a query uses the loaded table")
        assertEquals(listOf(madrid.path), vm.state.value.hits.map { it.photo.path })

        // A second Search screen finds it built.
        vms.own(PhotoSearchViewModel(MockPhotosRepository(library), countryTable = table))
        testScheduler.advanceUntilIdle()
        assertEquals(1, loads)
    }

    /** ⚠⚠ A table that cannot be built, or photos that cannot be read: could not look, never "no country". */
    @Test
    fun aFailedLoadOrRead_couldNotLook() = vmTest(dispatcher) { vms ->
        val broken = CountryTable(StandardTestDispatcher(testScheduler)) { error("no table") }
        val vm = vms.own(PhotoSearchViewModel(MockPhotosRepository(library), countryTable = broken))
        vm.onQueryChanged("Portugal")
        testScheduler.advanceUntilIdle()
        assertTrue(PhotoHitSource.COUNTRY in vm.state.value.couldNotLook, "${vm.state.value.couldNotLook}")
        assertNull(vm.state.value.countryStatus)

        val failing = search(vms, MockPhotosRepository(library).apply { countryPhotosFail = true }, "Portugal")
        assertTrue(PhotoHitSource.COUNTRY in failing.couldNotLook)
        assertTrue(failing.layout.body is Body.CouldNotLook || PhotoSearchCopy.COUNTRY_FAILED in failing.layout.notes, "${failing.layout}")
        val withHits = search(vms, MockPhotosRepository(library + photo("portugal.jpg", 9)).apply { countryPhotosFail = true }, "Portugal")
        assertTrue(PhotoSearchCopy.COUNTRY_FAILED in withHits.layout.notes, "${withHits.layout.notes}")
    }

    // ── PM-D3, with countries ───────────────────────────────────────────────────────────────────

    private val munich = PhotoPlace("m", "Marienplatz", "München", 481_374_000L, 115_755_000L)

    /** ⚠⚠ A country name is not an unknown place: no "No place called "Portugal"" beside its photos. */
    @Test
    fun aCountryNameIsNeverAnUnknownPlace() = vmTest(dispatcher) { vms ->
        val withPlaces = search(vms, MockPhotosRepository(library, places = listOf(munich)), "in Portugal")
        assertEquals(3, withPlaces.hits.size)
        assertTrue(withPlaces.layout.notes.none { "place" in it }, "${withPlaces.layout.notes}")

        // ⚠ And a Photos-only user (no places) finds Portugal without being told about Timeline.
        val photosOnly = search(vms, MockPhotosRepository(library), "in Portugal")
        assertEquals(3, photosOnly.hits.size)
        assertTrue(PhotoSearchCopy.NO_PLACES !in photosOnly.layout.notes, "${photosOnly.layout.notes}")
    }

    @Test
    fun neitherAPlaceNorACountry_isSaid() = vmTest(dispatcher) { vms ->
        val withPlaces = search(vms, MockPhotosRepository(library, places = listOf(munich)), "in Lisbon")
        val body = withPlaces.layout.body as Body.Empty
        assertTrue(body.text.startsWith(PhotoSearchCopy.unknownPlaceOrCountry("Lisbon")), body.text)
        assertTrue("countries" in body.text, body.text)

        val photosOnly = search(vms, MockPhotosRepository(library), "in Lisbon")
        assertEquals(Body.Empty("${PhotoSearchCopy.unknownCountry("Lisbon")} ${PhotoSearchCopy.NO_PLACES}"), photosOnly.layout.body)

        // Beside other hits, the note.
        val named = photo("in lisbon.jpg", 9)
        val beside = search(vms, MockPhotosRepository(listOf(named), places = listOf(munich)), "in Lisbon")
        assertTrue(PhotoSearchCopy.unknownPlaceOrCountry("Lisbon") in beside.layout.notes, "${beside.layout.notes}")
    }

    /**
     * ⚠⚠ An empty answer from a read that stopped at its budget never says "none": a neighbour's photos
     * can fill the budget before an older trip is reached.
     */
    @Test
    fun anEmptyCutAnswer_saysOnlyTheNewestWereLookedThrough() {
        fun notes(cut: Boolean) = PhotoSearchUiState(
            query = "Austria", settled = true,
            countryStatus = CountrySearchStatus.Matched(listOf("AT"), listOf("Austria"), cut = cut),
        ).layout.notes
        assertTrue(PhotoSearchCopy.noPhotosInSoFar(listOf("Austria")) in notes(cut = true), "${notes(true)}")
        assertFalse(PhotoSearchCopy.noPhotosIn(listOf("Austria")) in notes(cut = true), "${notes(true)}")
        assertTrue(PhotoSearchCopy.noPhotosIn(listOf("Austria")) in notes(cut = false), "${notes(false)}")
    }

    /** "the Netherlands", as the badge writes it, and German's articles, dative included. */
    @Test
    fun aLeadingArticleIsSkipped() {
        fun named(q: String) = countriesNamed(lookup, placeQuery(q)!!)
        assertEquals(listOf("NL"), named("in the Netherlands"))
        assertEquals(listOf("GB"), named("the UK"))
        assertEquals(listOf("CH"), named("in der Schweiz"))
        assertEquals(listOf("NL"), named("in den Niederlanden"))
        assertEquals(emptyList(), named("the"), "an article alone is no country")
    }

    /** ⚠ A short bare word in one of 26 languages is an everyday word in another: capitals or "in". */
    @Test
    fun aShortBareWordNamesNoCountry_unlessInCapitalsOrAnchored() {
        fun named(q: String) = countriesNamed(lookup, placeQuery(q)!!)
        assertEquals(emptyList(), named("man"))
        assertEquals(emptyList(), named("y"))
        assertEquals(listOf("IM"), named("in man"))
        assertEquals(listOf("GB"), named("UK"))
        assertEquals(listOf("US"), named("USA"))
        assertEquals(listOf("PE"), named("peru"))
    }

    /**
     * ⚠⚠ `countryAt` puts a point up to 3 km off the drawn coast in the country, so the boxes read for it
     * reach that far too: Cabo da Roca and Nordkapp are read for Portugal and Norway.
     */
    @Test
    fun theBoxesReachAsFarOffTheCoastAsTheBorders() {
        fun inside(code: String, latE7: Long, lngE7: Long) = countryAreas(lookup.boundsOf(org.tenshu.country.CountryCode(code)))
            .any { latE7 >= it.minLatE7 && latE7 < it.endLatE7 && lngE7 >= it.minLngE7 && lngE7 < it.endLngE7 }
        assertEquals("PT", lookup.countryAt(387_804_000, -95_007_000)?.alpha2)
        assertTrue(inside("PT", 387_804_000L, -95_007_000L), "Cabo da Roca")
        assertEquals("NO", lookup.countryAt(711_708_000, 257_838_000)?.alpha2)
        assertTrue(inside("NO", 711_708_000L, 257_838_000L), "Nordkapp")
    }

    /** A country named with no photo taken there: the empty answer says so, and why it may be wrong. */
    @Test
    fun aCountryWithNoPhotos_isNamedUnderTheEmptyAnswer() = vmTest(dispatcher) { vms ->
        val state = search(vms, MockPhotosRepository(library), "Netherlands")
        assertEquals(Body.Empty(PhotoSearchCopy.empty("Netherlands")), state.layout.body)
        assertTrue(
            "None of your photos with a location were taken in the Netherlands." in state.layout.notes,
            "${state.layout.notes}",
        )
        assertEquals(
            "None of your photos with a location were taken in the Republic of the Congo or the Democratic Republic of the Congo.",
            PhotoSearchCopy.noPhotosIn(listOf("Republic of the Congo", "Democratic Republic of the Congo")),
        )
    }

    /**
     * ⚠ A country named is looking; no such country is not (as PS-1's no places): the table answered
     * without a photo read, so name and tag failing beside it is "nothing was looked through".
     */
    @Test
    fun aCountryNamedIsLooking_noSuchCountryIsNot() {
        val failed = setOf(PhotoHitSource.NAME, PhotoHitSource.CAPTION, PhotoHitSource.PLACE, PhotoHitSource.LABEL, PhotoHitSource.SEMANTIC)
        fun body(status: CountrySearchStatus?) = PhotoSearchUiState(
            query = "atlantis", settled = true, couldNotLook = failed, countryStatus = status,
            semanticStatus = app.tenshu.photos.model.SemanticSearchStatus.Failed,
        ).layout.body
        assertEquals(Body.CouldNotLook(PhotoSearchCopy.couldNotLook(nothingLooked = true)), body(CountrySearchStatus.NoSuchCountry(placeQuery("atlantis")!!)))
        assertEquals(Body.CouldNotLook(PhotoSearchCopy.couldNotLook(nothingLooked = false)), body(CountrySearchStatus.Matched(listOf("PT"), listOf("Portugal"))))
        assertEquals(Body.CouldNotLook(PhotoSearchCopy.couldNotLook(nothingLooked = true)), body(null))
    }

    // ── the badge's name ────────────────────────────────────────────────────────────────────────

    @Test
    fun theBadgeNamesTheCountryInTheCopysLanguage() {
        assertEquals("Portugal", PhotoSearchCopy.countryName("PT", "en-US"))
        assertEquals("the Netherlands", PhotoSearchCopy.countryName("NL", "en"))
        assertEquals("the United States of America", PhotoSearchCopy.countryName("US", "en"))
        assertEquals("the Bahamas", PhotoSearchCopy.countryName("BS", "en"))
        assertEquals("the Czech Republic", PhotoSearchCopy.countryName("CZ", "en"))
        assertEquals("the Isle of Man", PhotoSearchCopy.countryName("IM", "en"))
        assertEquals("Vatican City", PhotoSearchCopy.countryName("VA", "en"))
        assertEquals("Schweiz", PhotoSearchCopy.countryName("CH", "de-CH"))
        assertEquals("Niederlande", PhotoSearchCopy.countryName("NL", "de"))
        // ⚠ A language Photos' copy is not written in gets the English name: the template is English.
        assertEquals("Germany", PhotoSearchCopy.countryName("DE", "fr-FR"))
        val hit = PhotoHit(lisbon, setOf(PhotoHitSource.COUNTRY), matchedCountry = "PT")
        assertEquals("in Portugal", PhotoSearchCopy.badge(hit))
    }

    // ── the read's areas ────────────────────────────────────────────────────────────────────────

    /** Portugal is its mainland, Madeira and the Azores: separate small reads, the mainland first. */
    @Test
    fun aCountrysPartsAreSeparateAreas_nearOnesJoined_theLargestFirst() {
        val areas = countryAreas(lookup.boundsOf(CountryCode("PT")))
        assertTrue(areas.size in 3..6, "mainland, Madeira, the Azores: $areas")
        assertTrue(lisbon in areas.first() && porto in areas.first(), "the mainland first")
        for (p in listOf(lisbon, porto, funchal, photo("ponta-delgada.jpg", 0, 37.7412, -25.6756))) {
            assertTrue(areas.any { p in it }, p.path)
        }
        assertFalse(areas.any { atSea in it }, "no box across the Atlantic")
        // ⚠ Without the join, Greece's islands are a read each.
        val greece = lookup.boundsOf(CountryCode("GR"))
        assertTrue(countryAreas(greece).size < greece.size / 10, "${countryAreas(greece).size} of ${greece.size}")
        assertTrue(countryAreas(greece, joinDeg = 0.0).size > countryAreas(greece).size)
        // Every area is a real box, none wrapping the antimeridian.
        for (c in listOf("US", "RU", "FJ", "NZ", "FR")) {
            for (a in countryAreas(lookup.boundsOf(CountryCode(c)))) assertTrue(a.minLngE7 < a.endLngE7 && a.minLatE7 < a.endLatE7, c)
        }
        assertTrue(countryAreas(emptyList()).isEmpty())
    }

    /** ⚠ No two areas are near each other once merged: a merged box can reach a part neither did. */
    @Test
    fun mergedAreasAreMergedAgain() {
        fun box(lat0: Double, lat1: Double, lng0: Double, lng1: Double) = org.tenshu.country.CountryBounds(
            (lat0 * 1e7).toInt(), (lat1 * 1e7).toInt(), (lng0 * 1e7).toInt(), (lng1 * 1e7).toInt(),
        )
        // a and b join (1 degree apart); c is near their union's corner, but 2.2 degrees east of a
        // and 3 degrees south of b.
        val a = box(0.0, 1.0, 0.0, 1.0)
        val b = box(2.0, 3.0, 2.0, 3.0)
        val c = box(-1.2, -1.0, 3.2, 3.4)
        assertEquals(3, countryAreas(listOf(a, c), joinDeg = 1.5).size + countryAreas(listOf(b), joinDeg = 1.5).size, "c joins neither alone")
        assertEquals(1, countryAreas(listOf(a, b, c), joinDeg = 1.5).size)
    }

    @Test
    fun theCopyHasNoEmDashes() {
        val q = placeQuery("in X")!!
        val lines = listOf(
            PhotoSearchCopy.COUNTRY_FAILED, PhotoSearchCopy.unknownPlaceOrCountry("X"), PhotoSearchCopy.unknownCountry("X"),
            PhotoSearchCopy.noPhotosIn(listOf("X")), PhotoSearchCopy.noPhotosIn(listOf("X", "Y")),
            PhotoSearchCopy.noPhotosInSoFar(listOf("X")),
            PhotoSearchCopy.placeAnswer(PlaceSearchStatus.NoSuchPlace(q), CountrySearchStatus.NoSuchCountry(q))!!,
            PhotoSearchCopy.placeAnswer(PlaceSearchStatus.NoPlaces(q), CountrySearchStatus.NoSuchCountry(q))!!,
        )
        lines.forEach { assertFalse('—' in it, it) }
    }
}
