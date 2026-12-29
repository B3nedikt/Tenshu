package app.tenshu.photos

import app.tenshu.photos.data.MockPhotosRepository
import app.tenshu.photos.data.PhotosRepository
import app.tenshu.photos.model.Photo
import app.tenshu.photos.ui.screens.places.PhotoMapPoint
import app.tenshu.photos.ui.screens.places.PlacesMapArea
import app.tenshu.photos.ui.screens.places.PlacesMapCopy
import app.tenshu.photos.ui.screens.places.PlacesMapItem
import app.tenshu.photos.ui.screens.places.PlacesMapViewModel
import app.tenshu.photos.ui.screens.places.PlacesMapLayout
import app.tenshu.photos.ui.screens.places.currentDayAt
import app.tenshu.photos.ui.screens.places.currentPhotoAt
import app.tenshu.photos.ui.screens.places.placesMapLayoutFor
import app.tenshu.photos.ui.screens.places.placesMapItems
import app.tenshu.photos.ui.screens.places.placesMapPhotos
import app.tenshu.photos.ui.screens.places.placesInArea
import app.tenshu.photos.ui.screens.places.placesMapPoints
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.tenshu.viewmodel.test.vmTest

/**
 * The places map's rules (`photos-places-map.md` PM-2, §4.1): which photographs it shows, how its
 * list groups them, and which photograph the circle sits on for a scroll position.
 */
class PlacesMapTest {

    private val dispatcher = StandardTestDispatcher()

    @BeforeTest fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest fun tearDown() = Dispatchers.resetMain()

    private val day = 86_400_000L

    /** UTC days: the fixed day-start the tests answer the timezone question with. */
    private val dayStart: (Long) -> Long = { it - ((it % day) + day) % day }

    private fun photo(
        name: String,
        at: Long,
        lat: Long? = 481_371_000L,
        lng: Long? = 115_754_000L,
        video: Boolean = false,
    ) = Photo("/Camera/$name.jpg", at, isVideo = video, latE7 = lat, lngE7 = lng)

    // ── the coordinate filter ────────────────────────────────────────────────────────────────

    @Test
    fun onlyPhotographsWithBothHalvesOfACoordinateAreOnTheScreen() {
        val placed = photo("placed", 5 * day)
        val shown = placesMapPhotos(
            listOf(
                placed,
                photo("none", 4 * day, lat = null, lng = null),
                photo("latOnly", 3 * day, lng = null),
                photo("lngOnly", 2 * day, lat = null),
            ),
        )
        assertEquals(listOf(placed), shown, "a photo without a coordinate is never on the places map")
    }

    @Test
    fun aVideoWithACoordinateIsOnTheMap_andOneWithoutIsNot() {
        val still = photo("still", 2 * day)
        val clip = photo("clip", 3 * day, video = true)
        val shown = placesMapPhotos(listOf(clip, still, photo("nowhereClip", 4 * day, lat = null, lng = null, video = true)))
        assertEquals(listOf(clip, still), shown, "PM-D8: a video recorded somewhere is on the map")
    }

    @Test
    fun theListIsNewestFirstWhateverOrderTheReadAnswered() {
        val old = photo("old", 1 * day)
        val new = photo("new", 9 * day)
        assertEquals(listOf(new, old), placesMapPhotos(listOf(old, new)))
    }

    @Test
    fun everyPhotographOnTheListIsOnePointOfTheHeatMap() {
        val a = photo("a", 2 * day, lat = 10L, lng = 20L)
        val b = photo("b", 1 * day, lat = 30L, lng = 40L)
        assertEquals(listOf(PhotoMapPoint(10L, 20L), PhotoMapPoint(30L, 40L)), placesMapPoints(listOf(a, b)))
    }

    // ── grouping by day ──────────────────────────────────────────────────────────────────────

    @Test
    fun theListIsGroupedByDayNewestFirst_eachHeaderCountingItsDay() {
        val a = photo("a", 3 * day + 5_000)
        val b = photo("b", 3 * day + 1_000)
        val c = photo("c", 1 * day + 7_000)
        val items = placesMapItems(listOf(a, b, c), dayStart)
        assertEquals(
            listOf(
                PlacesMapItem.DayHeader(3 * day, 2),
                PlacesMapItem.Tile(a),
                PlacesMapItem.Tile(b),
                PlacesMapItem.DayHeader(1 * day, 1),
                PlacesMapItem.Tile(c),
            ),
            items,
        )
    }

    @Test
    fun anEmptyLibraryHasNoRows() {
        assertTrue(placesMapItems(emptyList(), dayStart).isEmpty())
    }

    // ── the current photograph from the scroll ───────────────────────────────────────────────

    private val a = photo("a", 3 * day + 5_000)
    private val b = photo("b", 3 * day + 1_000)
    private val c = photo("c", 1 * day + 7_000)

    /** 0: header(day 3), 1: a, 2: b, 3: header(day 1), 4: c */
    private val items = placesMapItems(listOf(a, b, c), dayStart)

    @Test
    fun onAPhotographsRow_thatPhotographIsCurrent() {
        assertEquals(a, currentPhotoAt(items, 1))
        assertEquals(b, currentPhotoAt(items, 2))
        assertEquals(c, currentPhotoAt(items, 4))
    }

    @Test
    fun onADayHeader_theFirstPhotographUnderItIsCurrent() {
        assertEquals(a, currentPhotoAt(items, 0), "the top of the list is the newest photograph")
        assertEquals(c, currentPhotoAt(items, 3), "a header names the day the circle is in, not the day above")
    }

    @Test
    fun anIndexPastTheEndIsTheLastPhotograph_neverNothing() {
        assertEquals(c, currentPhotoAt(items, 99))
        assertEquals(a, currentPhotoAt(items, -3))
    }

    @Test
    fun noPhotographs_noCurrent() {
        assertNull(currentPhotoAt(emptyList(), 0))
        assertNull(currentPhotoAt(listOf(PlacesMapItem.DayHeader(0L, 0)), 0))
    }

    // ── the view model ───────────────────────────────────────────────────────────────────────

    /** Counts reads, so "scrolling never reads" is observable. */
    private class CountingRepo(
        photos: List<Photo>,
        private val fails: Boolean = false,
        private val inner: MockPhotosRepository = MockPhotosRepository(photos),
    ) : PhotosRepository by inner {
        var reads = 0
        var imageOnlyReads = 0
        override suspend fun allMediaRead(): List<Photo>? {
            reads++
            return if (fails) null else inner.allMediaRead()
        }
        override suspend fun allPhotosRead(): List<Photo>? {
            imageOnlyReads++
            return inner.allPhotosRead()
        }
    }

    @Test
    fun scrollingMovesTheCurrentPhotograph_andNeverReadsAgain() = vmTest(dispatcher) { vms ->
        val repo = CountingRepo(listOf(c, a, photo("nowhere", 2 * day, lat = null, lng = null), b))
        val vm = vms.own(PlacesMapViewModel(repo, dayStart))
        testScheduler.advanceUntilIdle()

        val state = vm.state.value
        assertFalse(state.loading)
        assertEquals(listOf(a, b, c), state.photos, "no coordinate, not on the screen")
        assertEquals(3, state.points.size)
        assertEquals(a, state.current, "before any scroll the circle is on the newest photograph")

        vm.onFirstVisibleItem(2)
        assertEquals(b, vm.state.value.current)
        vm.onFirstVisibleItem(3)
        testScheduler.advanceUntilIdle()
        assertEquals(c, vm.state.value.current)
        assertEquals(1, repo.reads, "PM-D8: one library read per screen; a scroll is arithmetic")
    }

    @Test
    fun theScreenReadsPhotosAndVideos_neverTheImagesOnlyRead() = vmTest(dispatcher) { vms ->
        val clip = photo("clip", 10 * day, video = true)
        val repo = CountingRepo(listOf(clip, a, b))
        val vm = vms.own(PlacesMapViewModel(repo, dayStart))
        testScheduler.advanceUntilIdle()

        assertEquals(clip, vm.state.value.photos.first(), "the newest item, a video, is on the map")
        assertEquals(1, repo.reads)
        assertEquals(0, repo.imageOnlyReads, "the images-only read would drop the video before the filter sees it")
    }

    @Test
    fun aScrollBeforeTheReadLands_isWhereTheCircleStarts() = vmTest(dispatcher) { vms ->
        val repo = CountingRepo(listOf(a, b, c))
        val vm = vms.own(PlacesMapViewModel(repo, dayStart))
        vm.onFirstVisibleItem(4)
        testScheduler.advanceUntilIdle()
        assertEquals(c, vm.state.value.current)
    }

    @Test
    fun aFailedReadIsAFailure_neverAnEmptyMap() = vmTest(dispatcher) { vms ->
        val repo = CountingRepo(listOf(a), fails = true)
        val vm = vms.own(PlacesMapViewModel(repo, dayStart))
        testScheduler.advanceUntilIdle()
        val state = vm.state.value
        assertTrue(state.failed)
        assertFalse(state.isEmpty, "a library that could not be read is not a library with no locations")

        vm.retry()
        testScheduler.advanceUntilIdle()
        assertEquals(2, repo.reads)
    }

    @Test
    fun aLibraryWithNoLocationsSaysSo() = vmTest(dispatcher) { vms ->
        val vm = vms.own(PlacesMapViewModel(CountingRepo(listOf(photo("x", day, lat = null, lng = null))), dayStart))
        testScheduler.advanceUntilIdle()
        assertTrue(vm.state.value.isEmpty)
        assertNull(vm.state.value.current)
    }

    // ── the list follows the map (PM-3, PM-D7) ───────────────────────────────────────────────

    private val munich = photo("munich", 5 * day, lat = 481_371_000L, lng = 115_754_000L)
    private val rome = photo("rome", 4 * day, lat = 419_028_000L, lng = 124_964_000L)
    private val fiji = photo("fiji", 3 * day, lat = -177_000_000L, lng = 1_784_000_000L)
    private val samoa = photo("samoa", 2 * day, lat = -138_000_000L, lng = -1_717_000_000L)
    private val greenwich = photo("greenwich", 1 * day, lat = 514_800_000L, lng = 0L)

    /** Bavaria, roughly: Munich in, Rome out. */
    private val bavaria = PlacesMapArea.ofDegrees(south = 47.0, west = 9.0, north = 50.5, east = 13.9)

    @Test
    fun theListHoldsOnlyThePhotographsInsideTheArea() {
        assertEquals(listOf(munich), placesInArea(listOf(munich, rome, greenwich), bavaria))
    }

    @Test
    fun anAreaOverTheAntimeridianHoldsBothSidesOfTheLineAndNotTheRestOfTheWorld() {
        // ⚠⚠ West 175°, east -170°: a plain `west..east` range is empty, its complement is the world.
        val pacific = PlacesMapArea.ofDegrees(south = -25.0, west = 175.0, north = -10.0, east = -170.0)
        assertEquals(listOf(fiji, samoa), placesInArea(listOf(munich, fiji, samoa, greenwich), pacific))
    }

    @Test
    fun theAreasEdgesAreInside() {
        val exact = PlacesMapArea(rome.latE7!!, rome.lngE7!!, rome.latE7!!, rome.lngE7!!)
        assertEquals(listOf(rome), placesInArea(listOf(munich, rome), exact))
    }

    @Test
    fun noArea_isShowAll() {
        val all = listOf(munich, rome)
        assertSame(all, placesInArea(all, null))
    }

    @Test
    fun aPhotographWithoutACoordinateIsInNoArea() {
        val world = PlacesMapArea.ofDegrees(-90.0, -180.0, 90.0, 180.0)
        assertEquals(listOf(munich), placesInArea(listOf(munich, photo("none", day, lat = null, lng = null)), world))
    }

    @Test
    fun movingTheMapNarrowsTheList_andNeverHandsTheMapANewPointsListOrOpening() = vmTest(dispatcher) { vms ->
        val repo = CountingRepo(listOf(munich, rome, greenwich))
        val vm = vms.own(PlacesMapViewModel(repo, dayStart))
        testScheduler.advanceUntilIdle()
        val before = vm.state.value
        assertFalse(before.following)

        vm.onVisibleArea(bavaria)
        val after = vm.state.value
        assertEquals(listOf(munich), after.photos)
        assertEquals(munich, after.current)
        assertTrue(after.following)
        assertEquals(3, after.libraryCount)
        // ⚠⚠ PM-D5: the map reopens on new points or a new opening. The list following the map must
        // reach neither, or a move of the map would move the map.
        assertSame(before.points, after.points)
        assertSame(before.mapPhotos, after.mapPhotos, "the pins' photos are the map's input too (§21)")
        assertEquals(before.opening, after.opening)
        assertEquals(1, repo.reads, "a move is arithmetic, not a read")
        // One photograph per point, in the points' order: a pin draws its own point's photo.
        assertEquals(after.points, after.mapPhotos.map { PhotoMapPoint(it.latE7!!, it.lngE7!!) })
        assertEquals(3, after.mapPhotos.size, "the whole library, whatever the area shows")
    }

    @Test
    fun showAll_widensTheListAgainAndReopensTheMap() = vmTest(dispatcher) { vms ->
        val vm = vms.own(PlacesMapViewModel(CountingRepo(listOf(munich, rome, greenwich)), dayStart))
        testScheduler.advanceUntilIdle()
        val points = vm.state.value.points
        vm.onVisibleArea(bavaria)

        vm.showAll()
        val state = vm.state.value
        assertNull(state.area)
        assertEquals(listOf(munich, rome, greenwich), state.photos)
        assertEquals(1, state.opening, "back at the library's extent, on installed data")
        assertSame(points, state.points)
    }

    @Test
    fun anEmptyAreaSaysSo_notThatNoPhotoHasALocation() = vmTest(dispatcher) { vms ->
        val vm = vms.own(PlacesMapViewModel(CountingRepo(listOf(munich)), dayStart))
        testScheduler.advanceUntilIdle()
        vm.onVisibleArea(PlacesMapArea.ofDegrees(40.0, 10.0, 42.0, 13.0))
        assertTrue(vm.state.value.isEmpty)
        assertNull(vm.state.value.current)
        assertEquals(PlacesMapCopy.AREA_EMPTY, vm.state.value.statusText)
    }

    @Test
    fun aRetriedReadKeepsTheAreaTheUserIsLookingAt() = vmTest(dispatcher) { vms ->
        val repo = CountingRepo(listOf(munich, rome))
        val vm = vms.own(PlacesMapViewModel(repo, dayStart))
        vm.onVisibleArea(bavaria) // before the read lands
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(munich), vm.state.value.photos)
        assertEquals(2, vm.state.value.libraryCount)
    }

    // ── the phone layout (PM-4) ──────────────────────────────────────────────────────────────

    @Test
    fun aPhoneHeldUprightGetsTheSheet_anythingWiderTheSideBySideLayout() {
        assertEquals(PlacesMapLayout.MAP_OVER_SHEET, placesMapLayoutFor(411f))
        assertEquals(PlacesMapLayout.MAP_OVER_SHEET, placesMapLayoutFor(599.9f))
        assertEquals(PlacesMapLayout.SIDE_BY_SIDE, placesMapLayoutFor(600f))
        assertEquals(PlacesMapLayout.SIDE_BY_SIDE, placesMapLayoutFor(891f), "a phone on its side")
    }

    @Test
    fun theSheetHeaderNamesTheDayTheCirclesPhotographWasTaken() {
        val newest = photo("newest", 9 * day + 10)
        val sameDay = photo("sameDay", 9 * day + 5)
        val older = photo("older", 4 * day + 1)
        val items = placesMapItems(listOf(newest, sameDay, older), dayStart)
        assertEquals(9 * day, currentDayAt(items, newest))
        assertEquals(9 * day, currentDayAt(items, sameDay))
        assertEquals(4 * day, currentDayAt(items, older))
        assertNull(currentDayAt(items, null), "no circle, no day")
        assertNull(currentDayAt(items, photo("elsewhere", day)), "a photograph the list does not hold names no day")
    }
}
