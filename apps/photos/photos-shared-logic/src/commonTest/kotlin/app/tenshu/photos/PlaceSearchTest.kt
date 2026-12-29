package app.tenshu.photos

import app.tenshu.photos.data.MockPhotosRepository
import app.tenshu.photos.model.DEFAULT_PLACE_RADIUS_M
import app.tenshu.photos.model.Photo
import app.tenshu.photos.model.PhotoHit
import app.tenshu.photos.model.PhotoHitSource
import app.tenshu.photos.model.PhotoPlace
import app.tenshu.photos.model.PlaceQuery
import app.tenshu.photos.model.PlaceSearchStatus
import app.tenshu.photos.model.distanceMetresE7
import app.tenshu.photos.model.photosTakenAt
import app.tenshu.photos.model.placeAreas
import app.tenshu.photos.model.placeMatches
import app.tenshu.photos.model.placeQuery
import app.tenshu.photos.ui.screens.search.PhotoSearchCopy
import app.tenshu.photos.ui.screens.search.PhotoSearchLayout.Body
import app.tenshu.photos.ui.screens.search.PhotoSearchUiState
import app.tenshu.photos.ui.screens.search.PhotoSearchViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.tenshu.viewmodel.test.vmTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Search by the user's own places (`photos-places-map.md` PS-1, PM-D3). */
class PlaceSearchTest {

    private val dispatcher = StandardTestDispatcher()

    // ⚠ The country table built before any search (PS-2): the view model's own load runs on another
    // thread, which `advanceUntilIdle` does not wait for.
    @BeforeTest fun setUp() {
        app.tenshu.photos.model.CountryTable.Bundled.loadNow()
        Dispatchers.setMain(dispatcher)
    }

    @AfterTest fun tearDown() = Dispatchers.resetMain()

    // ── fixtures: three places in Munich, one in Linz ───────────────────────────────────────────

    private val marienplatz = PhotoPlace("p1", "Marienplatz", "München", 481_374_000L, 115_755_000L)
    private val hauptbahnhof = PhotoPlace("p2", "Hauptbahnhof", "München", 481_402_000L, 115_600_000L)
    private val luitpold = PhotoPlace("p3", "Café Luitpold", "München", 481_443_000L, 115_745_000L)
    private val linz = PhotoPlace("p4", "Hauptplatz", "Linz", 483_057_000L, 142_864_000L)
    private val places = listOf(marienplatz, hauptbahnhof, luitpold, linz)

    /** About this many E7 units of latitude to a metre. */
    private val e7PerMetre = 1e7 / 111_320.0

    private fun photo(name: String, i: Int = 0, at: PhotoPlace? = null, northM: Double = 0.0) = Photo(
        "/Backup/Phone/$name", 10_000L - i, isVideo = false, contentId = "c$name",
        latE7 = at?.let { it.latE7 + (northM * e7PerMetre).toLong() },
        lngE7 = at?.lngE7,
    )

    private fun q(text: String): PlaceQuery = requireNotNull(placeQuery(text))

    // ── the matcher ───────────────────────────────────────────────────────────────────────────

    @Test
    fun anAnchorAsksAboutAPlace_aBareWordDoesNot() {
        assertEquals(PlaceQuery(listOf("Lisbon"), anchored = true), placeQuery("  in Lisbon "))
        assertEquals(PlaceQuery(listOf("Lisbon"), anchored = true), placeQuery("NEAR Lisbon"))
        assertEquals(PlaceQuery(listOf("dog"), anchored = false), placeQuery("dog"))
        // ⚠ An anchor still on its own is a word being typed, not a question about a place.
        assertEquals(PlaceQuery(listOf("in"), anchored = false), placeQuery("in"))
        // ⚠ "from" is not an anchor here: Photos parses no time, and "from 2019" is not a place.
        assertEquals(false, placeQuery("from 2019")?.anchored)
        assertNull(placeQuery("   "))
    }

    @Test
    fun everyWordStartsAWordOfTheLabelOrCity_inAnyCase() {
        assertTrue(placeMatches(luitpold, listOf("münchen")), "the city")
        assertTrue(placeMatches(luitpold, listOf("CAFÉ", "luit")), "the label, any case, word starts")
        assertTrue(placeMatches(luitpold, listOf("luitpold", "München")), "label and city together")
        assertFalse(placeMatches(luitpold, listOf("café", "linz")), "every word, not any")
        assertFalse(placeMatches(marienplatz, listOf("dog")))
    }

    /** ⚠ A word's start, never a substring: "in" must not find every place in Berlin. */
    @Test
    fun aWordInsideAnotherWord_isNotAMatch() {
        val berlin = PhotoPlace("b", "Alexanderplatz", "Berlin", 0L, 0L)
        assertFalse(placeMatches(berlin, listOf("in")))
        assertFalse(placeMatches(berlin, listOf("platz")))
        assertTrue(placeMatches(berlin, listOf("ber")))
    }

    // ── which photos belong ───────────────────────────────────────────────────────────────────

    /** Collections' radius, so search and the Places section agree. */
    @Test
    fun aPhotoWithinTheRadiusIsFound_oneBeyondItIsNot() {
        assertEquals(250.0, DEFAULT_PLACE_RADIUS_M)
        val near = photo("near.jpg", at = marienplatz, northM = 200.0)
        val far = photo("far.jpg", at = marienplatz, northM = 300.0)
        val none = photo("none.jpg")
        val found = photosTakenAt(listOf(near, far, none), listOf(marienplatz), places)
        assertEquals(listOf(near.path to "p1"), found.map { it.first.path to it.second.placeId })
    }

    /** ⚠⚠ Filed under its NEAREST place, as Collections does, even when only another was named. */
    @Test
    fun aPhotoNearerAnotherPlace_belongsToThatOne() {
        // Marienplatz and Café Luitpold are ~770 m apart; at 200 m north of Marienplatz both are
        // in reach of a wide radius, and the photo is Marienplatz's.
        val p = photo("square.jpg", at = marienplatz, northM = 200.0)
        assertTrue(photosTakenAt(listOf(p), listOf(luitpold), places, radiusM = 2_000.0).isEmpty())
        assertEquals(1, photosTakenAt(listOf(p), listOf(marienplatz), places, radiusM = 2_000.0).size)
    }

    // ── the areas the real read narrows to ────────────────────────────────────────────────────

    @Test
    fun nearbyPlacesShareOneArea_distantOnesDoNot_andEachHoldsItsRadius() {
        val munich = listOf(marienplatz, hauptbahnhof, luitpold)
        assertEquals(1, placeAreas(munich).size, "one city, one read")
        val areas = placeAreas(munich + linz)
        assertEquals(listOf(3, 1), areas.map { it.places }, "two cities, two reads, most places first")
        // A photo at the edge of a place's radius is inside its area, one far out is not.
        val edge = photo("edge.jpg", at = linz, northM = DEFAULT_PLACE_RADIUS_M - 1)
        val east = Photo("/e.jpg", 1, false, latE7 = linz.latE7, lngE7 = linz.lngE7 + 33_000L) // ~ 245 m east
        val out = photo("out.jpg", at = linz, northM = 5_000.0)
        assertTrue(edge in areas[1] && east in areas[1])
        assertFalse(out in areas[1])
        assertTrue(distanceMetresE7(linz.latE7, linz.lngE7, east.latE7!!, east.lngE7!!) <= DEFAULT_PLACE_RADIUS_M)
        assertEquals(1, placeAreas(munich + linz, maxAreas = 1).size, "capped")
    }

    /**
     * ⚠⚠ The box holds the whole circle, measured with the same earth as [distanceMetresE7]: a photo
     * 249.9 m due north or east of a place is inside its area. With 111,320 m to a degree it was not.
     */
    @Test
    fun theAreaHoldsTheWholeRadius_atItsEdge() {
        val area = placeAreas(listOf(linz)).single()
        // E7 units of latitude and longitude for 249.9 m, from the haversine's own earth.
        val perDegree = 6_371_000.0 * kotlin.math.PI / 180.0
        val dLat = (249.9 / perDegree * 1e7).toLong()
        val dLng = (249.9 / (perDegree * kotlin.math.cos(linz.latE7 / 1e7 * kotlin.math.PI / 180.0)) * 1e7).toLong()
        val north = Photo("/n.jpg", 1, false, latE7 = linz.latE7 + dLat, lngE7 = linz.lngE7)
        val east = Photo("/e.jpg", 1, false, latE7 = linz.latE7, lngE7 = linz.lngE7 + dLng)
        listOf(north, east).forEach {
            assertTrue(distanceMetresE7(linz.latE7, linz.lngE7, it.latE7!!, it.lngE7!!) <= DEFAULT_PLACE_RADIUS_M)
            assertTrue(it in area, "${it.path} is within the radius, so inside the area")
        }
    }

    // ── the search ────────────────────────────────────────────────────────────────────────────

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

    @Test
    fun aPhotoTakenAtANamedPlaceIsFound_andItsBadgeNamesThePlace() = vmTest(dispatcher) { vms ->
        val there = photo("IMG_1.jpg", at = luitpold, northM = 50.0)
        val elsewhere = photo("IMG_2.jpg", 1, at = linz)
        val state = search(vms, MockPhotosRepository(listOf(there, elsewhere), places = places), "luitpold")

        val hit = state.hits.single()
        assertEquals(there.path, hit.photo.path)
        assertEquals(setOf(PhotoHitSource.PLACE), hit.sources)
        assertEquals("at Café Luitpold, München", PhotoSearchCopy.badge(hit))
        assertEquals(PlaceSearchStatus.Matched(listOf("Café Luitpold")), state.placeStatus)
    }

    /** ⚠ The city is a match too, and a label that already says the city is not repeated. */
    @Test
    fun theCityFindsEveryPlaceInIt() = vmTest(dispatcher) { vms ->
        val a = photo("a.jpg", 0, at = marienplatz)
        val b = photo("b.jpg", 1, at = hauptbahnhof)
        val c = photo("c.jpg", 2, at = linz)
        val state = search(vms, MockPhotosRepository(listOf(a, b, c), places = places), "in münchen")
        assertEquals(listOf(a.path, b.path), state.hits.map { it.photo.path }, "newest first")
        assertEquals("at Hauptplatz, Linz", PhotoSearchCopy.badge(PhotoHit(c, setOf(PhotoHitSource.PLACE), matchedPlace = linz)))
        assertEquals(
            "at Linz Hauptplatz",
            PhotoSearchCopy.badge(PhotoHit(c, setOf(PhotoHitSource.PLACE), matchedPlace = linz.copy(label = "Linz Hauptplatz"))),
        )
    }

    /** Ranked after the user's own caption, before a model's tag (`photos-places-map.md` §3.1). */
    @Test
    fun aPlaceRanksAfterTheCaption_andBeforeATag() = vmTest(dispatcher) { vms ->
        val tagged = photo("IMG_1.jpg", 0) // newest, but a model's tag only
        val placed = photo("IMG_2.jpg", 1, at = marienplatz)
        val both = photo("IMG_3.jpg", 2, at = marienplatz)
        val captioned = photo("IMG_4.jpg", 3, at = marienplatz)
        val repo = MockPhotosRepository(listOf(tagged, placed, both, captioned), places = places).apply {
            label(tagged.path, "Marienplatz")
            label(both.path, "Marienplatz")
            userCaptions[captioned.contentId] = "Marienplatz at noon"
        }
        val state = search(vms, repo, "marienplatz")

        assertEquals(listOf(captioned.path, placed.path, both.path, tagged.path), state.hits.map { it.photo.path })
        val byPath = state.hits.associateBy { it.photo.path }
        assertEquals(PhotoHitSource.CAPTION, byPath.getValue(captioned.path).primarySource)
        assertEquals(PhotoHitSource.PLACE, byPath.getValue(both.path).primarySource)
        assertEquals(setOf(PhotoHitSource.PLACE, PhotoHitSource.LABEL), byPath.getValue(both.path).sources)
    }

    /** The cap line says the list was cut only when it was: 60 hits are all of them, 61 are not. */
    @Test
    fun theListSaysItWasCut_onlyPastTheLimit() = vmTest(dispatcher) { vms ->
        val limit = PhotoSearchViewModel.PLACE_LIMIT
        fun library(n: Int) = (0 until n).map { photo("IMG_$it.jpg", it, at = marienplatz) }
        val exact = search(vms, MockPhotosRepository(library(limit), places = places), "marienplatz")
        assertEquals(limit, exact.hits.size)
        assertFalse(exact.capped, "exactly the limit is not cut")
        val more = search(vms, MockPhotosRepository(library(limit + 1), places = places), "marienplatz")
        assertEquals(limit, more.hits.size)
        assertTrue(more.capped, "past the limit, the list says so")
        assertEquals(PlaceSearchStatus.Matched(listOf("Marienplatz"), cut = true), more.placeStatus)
    }

    // ── PM-D3: a place we don't know is said, never "nothing matched" ──────────────────────────

    @Test
    fun anUnknownPlaceAskedFor_isSaid_notAnsweredAsNothingMatched() = vmTest(dispatcher) { vms ->
        val state = search(vms, MockPhotosRepository(listOf(photo("a.jpg", at = marienplatz)), places = places), "in Lisbon")

        val body = state.layout.body as Body.Empty
        // PS-2: the country table was asked too, so the line says neither.
        assertTrue(body.text.startsWith("No place or country called \"Lisbon\"."), body.text)
        assertFalse("No photos match" in body.text, body.text)
        assertTrue(state.layout.notes.none { "Lisbon" in it }, "said once, in the body: ${state.layout.notes}")
    }

    /** ⚠ Other sources' hits are not photos taken there, so the line stays beside them. */
    @Test
    fun anUnknownPlaceIsSaid_evenWithOtherHits() = vmTest(dispatcher) { vms ->
        val named = photo("in lisbon.jpg")
        val state = search(vms, MockPhotosRepository(listOf(named), places = places), "in Lisbon")
        assertEquals(listOf(named.path), state.hits.map { it.photo.path })
        assertTrue(PhotoSearchCopy.unknownPlaceOrCountry("Lisbon") in state.layout.notes, "${state.layout.notes}")
    }

    /** ⚠ A bare word that names no place is not a question about one: no line under "dog". */
    @Test
    fun aBareWordNamingNoPlace_saysNothingAboutPlaces() = vmTest(dispatcher) { vms ->
        val state = search(vms, MockPhotosRepository(listOf(photo("a.jpg")), places = places), "dog")
        assertEquals(Body.Empty(PhotoSearchCopy.empty("dog")), state.layout.body)
        assertTrue(state.layout.notes.none { "place" in it }, "${state.layout.notes}")
    }

    /** ⚠⚠ A Photos-only user has no places (no Timeline), and is told why. */
    @Test
    fun withNoPlacesAtAll_theUserIsToldWhy() = vmTest(dispatcher) { vms ->
        val repo = MockPhotosRepository(listOf(photo("a.jpg")))
        val asked = search(vms, repo, "in Lisbon")
        val body = asked.layout.body as Body.Empty
        assertTrue(PhotoSearchCopy.NO_PLACES in body.text && "Lisbon" in body.text, body.text)
        assertFalse("No photos match" in body.text, body.text)

        // A bare word that found nothing: the empty line stands, and the reason is beside it.
        val bare = search(vms, repo, "Lisbon")
        assertEquals(Body.Empty(PhotoSearchCopy.empty("Lisbon")), bare.layout.body)
        assertTrue(PhotoSearchCopy.NO_PLACES in bare.layout.notes, "${bare.layout.notes}")
        assertTrue("Timeline" in PhotoSearchCopy.NO_PLACES)
    }

    /** A place matched with no photo taken there: the empty answer says which. */
    @Test
    fun aMatchedPlaceWithNoPhotos_isNamedUnderTheEmptyAnswer() = vmTest(dispatcher) { vms ->
        val state = search(vms, MockPhotosRepository(listOf(photo("a.jpg", at = linz)), places = places), "luitpold")
        assertEquals(Body.Empty(PhotoSearchCopy.empty("luitpold")), state.layout.body)
        assertTrue(PhotoSearchCopy.noPhotosAt(listOf("Café Luitpold")) in state.layout.notes, "${state.layout.notes}")
    }

    /** ⚠⚠ A failed read is could-not-look, like the caption source, never "no such place". */
    @Test
    fun aFailedPlacesRead_orPhotoRead_couldNotLook() = vmTest(dispatcher) { vms ->
        val named = photo("marienplatz.jpg", at = marienplatz)
        for (fail in listOf<MockPhotosRepository.() -> Unit>({ placesReadFails = true }, { placePhotosFail = true })) {
            val repo = MockPhotosRepository(listOf(named), places = places).apply(fail)
            val state = search(vms, repo, "marienplatz")
            assertTrue(PhotoHitSource.PLACE in state.couldNotLook, "${state.couldNotLook}")
            assertNull(state.placeStatus)
            assertTrue(PhotoSearchCopy.PLACE_FAILED in state.layout.notes, "${state.layout.notes}")
        }
        // Nothing else found and the place read failed: could not look, not "no such place".
        val repo = MockPhotosRepository(emptyList(), places = places).apply { placesReadFails = true }
        val state = search(vms, repo, "in Lisbon")
        assertTrue(state.layout.body is Body.CouldNotLook, "${state.layout.body}")
    }

    /** ⚠ Places answering is looking: name and caption failing beside it is not "nothing looked through". */
    @Test
    fun placesAnswering_isLooking() {
        val failedElsewhere = setOf(PhotoHitSource.NAME, PhotoHitSource.CAPTION, PhotoHitSource.LABEL, PhotoHitSource.SEMANTIC)
        fun layout(status: PlaceSearchStatus?) = PhotoSearchUiState(
            query = "munich", settled = true, couldNotLook = failedElsewhere, placeStatus = status,
            semanticStatus = app.tenshu.photos.model.SemanticSearchStatus.Failed,
        ).layout.body
        assertEquals(Body.CouldNotLook(PhotoSearchCopy.couldNotLook(nothingLooked = false)), layout(PlaceSearchStatus.NoSuchPlace(q("munich"))))
        // ⚠ No places is not looking: there was nothing to look through.
        assertEquals(Body.CouldNotLook(PhotoSearchCopy.couldNotLook(nothingLooked = true)), layout(PlaceSearchStatus.NoPlaces(q("munich"))))
    }

    @Test
    fun theCopyHasNoEmDashes() {
        val lines = listOf(
            PhotoSearchCopy.NO_PLACES, PhotoSearchCopy.PLACE_FAILED, PhotoSearchCopy.unknownPlace("X"),
            PhotoSearchCopy.noPhotosAt(listOf("X")), PhotoSearchCopy.noPhotosAt(listOf("X", "Y")),
            PhotoSearchCopy.placeAnswer(PlaceSearchStatus.NoSuchPlace(q("in X")))!!,
            PhotoSearchCopy.placeAnswer(PlaceSearchStatus.NoPlaces(q("in X")))!!,
        )
        lines.forEach { assertFalse('—' in it, it) }
    }
}
