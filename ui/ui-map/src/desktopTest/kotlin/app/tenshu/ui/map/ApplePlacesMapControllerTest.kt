package app.tenshu.ui.map

import app.tenshu.macos.MacLiveMapView.PlacesEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Photos' places map on Apple Maps (`photos-feature-onboarding.md` §21, AP-2), against a fake view so
 * nothing contacts Apple: no view without the switch, and the camera fits only for a new opening (PM-D5).
 */
class ApplePlacesMapControllerTest {

    private class FakePort : ApplePlacesMapPort {
        val created = mutableListOf<Long>()
        val destroyed = mutableListOf<Long>()
        val fits = mutableListOf<Long>()
        val pointsSet = mutableListOf<ApplePlacesPoints>()
        val currents = mutableListOf<Int>()
        val thumbnails = mutableListOf<Int>()
        val hiddenCalls = mutableListOf<Boolean>()
        val events = ArrayDeque<PlacesEvent>()
        var createdHidden: Boolean? = null
        var failCreate = false
        val failedIds = mutableSetOf<Long>()
        private var next = 1L

        override fun create(windowHandle: Long, points: ApplePlacesPoints, dark: Boolean, hidden: Boolean, frame: AppleMapFrame): Long? {
            if (failCreate) return null
            createdHidden = hidden
            return next++.also(created::add)
        }

        override fun setPoints(id: Long, points: ApplePlacesPoints) { pointsSet += points }
        override fun setCurrent(id: Long, index: Int) { currents += index }
        override fun setThumbnail(id: Long, index: Int, bytes: ByteArray) { thumbnails += index }
        override fun fit(id: Long) { fits += id }
        override fun nextEvent(id: Long): PlacesEvent? = events.removeFirstOrNull()
        val placed = mutableListOf<AppleMapFrame>()
        override fun setFrame(id: Long, frame: AppleMapFrame) { placed += frame }
        override fun setHidden(id: Long, hidden: Boolean) { hiddenCalls += hidden }
        override fun setDark(id: Long, dark: Boolean) = Unit
        override fun hasFailed(id: Long) = id in failedIds
        override fun destroy(id: Long) { destroyed += id }
    }

    private val library = ApplePlacesPoints(doubleArrayOf(43.77, 41.90), doubleArrayOf(11.25, 12.49), longArrayOf(2L, 1L))
    private val frame = AppleMapFrame(0.0, 56.0, 800.0, 600.0)

    private fun inputs(
        enabled: Boolean = true,
        points: ApplePlacesPoints = library,
        current: Int = 0,
        opening: Int = 0,
        frame: AppleMapFrame? = this.frame,
        covered: Boolean = false,
    ) = ApplePlacesInputs(enabled, 42L, points, current, opening, frame, covered, dark = false)

    /** ⚠⚠ Off is off: creating the view is what talks to Apple (T-MR-05). */
    @Test
    fun noViewIsEverCreatedWithTheSwitchOff() {
        val port = FakePort()
        val controller = ApplePlacesMapController(port)
        repeat(3) { controller.sync(inputs(enabled = false)) }
        assertTrue(port.created.isEmpty())
        assertFalse(controller.hasView)
    }

    @Test
    fun turningTheSwitchOffDestroysTheViewOnTheNextPass() {
        val port = FakePort()
        val controller = ApplePlacesMapController(port)
        controller.sync(inputs())
        controller.sync(inputs(enabled = false))
        assertEquals(port.created, port.destroyed)
        assertFalse(controller.hasView)
    }

    /** Creating the view is the opening's fit; the same opening never fits again. */
    @Test
    fun creatingIsTheOpening_soTheSameOpeningNeverFitsAgain() {
        val port = FakePort()
        val controller = ApplePlacesMapController(port)
        controller.sync(inputs(opening = 3))
        repeat(3) { controller.sync(inputs(opening = 3)) }
        assertEquals(1, port.created.size)
        assertTrue(port.fits.isEmpty())
        assertEquals(listOf(0), port.currents, "the current photo is set once at creation")
    }

    /** ⚠⚠ PM-D5: a re-read and a new current photo never move the camera; *Show all* does. */
    @Test
    fun onlyANewOpeningFits_neverARereadOrANewCurrentPhoto() {
        val port = FakePort()
        val controller = ApplePlacesMapController(port)
        controller.sync(inputs())
        val reread = ApplePlacesPoints(doubleArrayOf(43.77), doubleArrayOf(11.25), longArrayOf(2L))
        controller.sync(inputs(points = reread, current = 0))
        controller.sync(inputs(points = reread, current = -1))
        assertTrue(port.fits.isEmpty(), "a re-read or the list's scroll moved the camera")
        assertEquals(listOf(reread), port.pointsSet)
        assertEquals(listOf(0, 0, -1), port.currents, "the current pin is set again after a re-read")

        controller.sync(inputs(points = reread, current = -1, opening = 1))
        assertEquals(1, port.fits.size, "Show all fits the library")
        assertEquals(1, port.created.size, "and keeps the view")
    }

    /**
     * Photographs outside the map place the view again, which frames the library unless the user has moved
     * it: only the native map knows. The first ones of a library that was empty do too.
     */
    @Test
    fun pointsWithAnotherExtentPlaceTheViewAgain_theSameExtentDoesNot() {
        val port = FakePort()
        val controller = ApplePlacesMapController(port)
        controller.sync(inputs(points = ApplePlacesPoints(doubleArrayOf(), doubleArrayOf(), longArrayOf()), current = -1))
        controller.sync(inputs())
        assertEquals(listOf(frame), port.placed)
        controller.sync(inputs(points = ApplePlacesPoints(library.latitudes.copyOf(), library.longitudes.copyOf(), library.times.copyOf())))
        assertEquals(listOf(frame), port.placed)
        assertTrue(port.fits.isEmpty())
    }

    /** A thumbnail asked for under the old list names another photo now: it is dropped. */
    @Test
    fun aThumbnailAskedUnderAnOlderListIsDropped() {
        val port = FakePort()
        val controller = ApplePlacesMapController(port)
        controller.sync(inputs())
        val asked = controller.points!!
        controller.deliverThumbnail(asked, 1, byteArrayOf(1))
        controller.sync(inputs(points = ApplePlacesPoints(doubleArrayOf(1.0), doubleArrayOf(2.0), longArrayOf(3L))))
        controller.deliverThumbnail(asked, 0, byteArrayOf(1))
        assertEquals(listOf(1), port.thumbnails)
    }

    @Test
    fun eventsAreHandedOnInOrder_andNoneWithoutAView() {
        val port = FakePort()
        val controller = ApplePlacesMapController(port)
        port.events += PlacesEvent.Open(1, 0)
        val seen = mutableListOf<PlacesEvent>()
        controller.drain { seen += it }
        assertTrue(seen.isEmpty(), "events read before any view")

        controller.sync(inputs())
        port.events += PlacesEvent.Area(41.0, 11.0, 44.0, 13.0)
        controller.drain { seen += it }
        assertEquals(listOf(PlacesEvent.Open(1, 0), PlacesEvent.Area(41.0, 11.0, 44.0, 13.0)), seen)
    }

    /** ⚠ An index names a photo only in the list it was raised under: a re-read renumbers them. */
    @Test
    fun anOpenOrAThumbnailFromAnOlderListIsDropped_anAreaIsNot() {
        val port = FakePort()
        val controller = ApplePlacesMapController(port)
        controller.sync(inputs())
        controller.sync(inputs(points = ApplePlacesPoints(doubleArrayOf(1.0), doubleArrayOf(2.0), longArrayOf(3L))))
        port.events += PlacesEvent.Open(1, 0)
        port.events += PlacesEvent.Thumbnail(1, 0)
        port.events += PlacesEvent.Area(41.0, 11.0, 44.0, 13.0)
        port.events += PlacesEvent.Open(0, 1)
        port.events += PlacesEvent.Thumbnail(0, 1)
        val seen = mutableListOf<PlacesEvent>()
        controller.drain { seen += it }
        assertEquals(
            listOf(PlacesEvent.Area(41.0, 11.0, 44.0, 13.0), PlacesEvent.Open(0, 1), PlacesEvent.Thumbnail(0, 1)),
            seen,
        )
    }

    /** A new view numbers its lists from 0 again. */
    @Test
    fun aNewViewCountsItsListsAfresh() {
        val port = FakePort()
        val controller = ApplePlacesMapController(port)
        controller.sync(inputs())
        controller.sync(inputs(points = ApplePlacesPoints(doubleArrayOf(1.0), doubleArrayOf(2.0), longArrayOf(3L))))
        controller.sync(inputs(enabled = false))
        controller.sync(inputs())
        port.events += PlacesEvent.Open(0, 0)
        val seen = mutableListOf<PlacesEvent>()
        controller.drain { seen += it }
        assertEquals(listOf<PlacesEvent>(PlacesEvent.Open(0, 0)), seen)
    }

    @Test
    fun coveredHidesTheView() {
        val port = FakePort()
        val controller = ApplePlacesMapController(port)
        controller.sync(inputs(covered = true))
        assertEquals(true, port.createdHidden)
        controller.sync(inputs())
        assertEquals(listOf(false), port.hiddenCalls)
    }

    /**
     * ⚠⚠ The black map after turning Apple Maps on (2026-12-26): MapKit's first load failed once, the view
     * was removed for good, and only closing and reopening the screen made another. A load failure now
     * gets another view by itself, after a wait.
     */
    @Test
    fun aMapThatDidNotLoadIsMadeAgainWithoutReopeningTheScreen() {
        val port = FakePort()
        var now = 0L
        val controller = ApplePlacesMapController(port, nowMs = { now })
        controller.sync(inputs(current = 1, opening = 2))
        port.failedIds += port.created.single()

        controller.sync(inputs(current = 1, opening = 2))
        assertEquals(port.created, port.destroyed, "the failed view is removed")
        assertFalse(controller.failed, "one failed load is not the end")
        assertTrue(controller.retrying)

        now = AppleMapRetry.DELAYS_MS.first() - 1
        controller.sync(inputs(current = 1, opening = 2))
        assertEquals(1, port.created.size, "no new view before the wait is over")

        now = AppleMapRetry.DELAYS_MS.first()
        controller.sync(inputs(current = 1, opening = 2))
        assertEquals(2, port.created.size)
        assertTrue(controller.hasView)
        assertFalse(controller.retrying)
        assertTrue(port.fits.isEmpty(), "the new view is still this opening: creating it fits")
        assertEquals(listOf(1, 1), port.currents, "and it gets the current photo")
    }

    /** ⚠⚠ Bounded: a map that keeps failing ends on the no-map surface, never in a loop against Apple. */
    @Test
    fun afterTheLastTryAFailureIsFinal() {
        val port = FakePort()
        var now = 0L
        val failures = mutableListOf<Boolean>()
        val controller = ApplePlacesMapController(port, nowMs = { now }, onLoadFailure = { failures += it })
        controller.sync(inputs())
        repeat(AppleMapRetry.DELAYS_MS.size + 3) {
            port.failedIds += port.created
            controller.sync(inputs())
            now += AppleMapRetry.DELAYS_MS.last()
            controller.sync(inputs())
        }
        assertTrue(controller.failed)
        assertFalse(controller.retrying)
        assertFalse(controller.hasView)
        assertEquals(1 + AppleMapRetry.DELAYS_MS.size, port.created.size, "one view, and one more per retry")
        assertEquals(port.created, port.destroyed)
        assertEquals(List(AppleMapRetry.DELAYS_MS.size) { false } + true, failures, "each failure is reported, the last as final")
    }

    /** ⚠⚠ Off is off while waiting too: the wait must not end in a view the user has turned off. */
    @Test
    fun turningTheSwitchOffWhileWaitingMakesNoView() {
        val port = FakePort()
        var now = 0L
        val controller = ApplePlacesMapController(port, nowMs = { now })
        controller.sync(inputs())
        port.failedIds += port.created.single()
        controller.sync(inputs())
        now = AppleMapRetry.DELAYS_MS.last()
        repeat(3) { controller.sync(inputs(enabled = false)) }
        assertEquals(1, port.created.size)
    }

    /** A view that cannot be created at all (no bridge) is not a load failure: nothing to wait for. */
    @Test
    fun aViewThatCannotBeCreatedIsFinalAtOnce() {
        val port = FakePort().apply { failCreate = true }
        var now = 0L
        val controller = ApplePlacesMapController(port, nowMs = { now })
        controller.sync(inputs())
        assertTrue(controller.failed)
        assertFalse(controller.retrying)
        port.failCreate = false
        now = AppleMapRetry.DELAYS_MS.last()
        controller.sync(inputs())
        assertTrue(port.created.isEmpty())
    }

    @Test
    fun noViewWithoutASize() {
        val port = FakePort()
        val controller = ApplePlacesMapController(port)
        controller.sync(inputs(frame = null))
        controller.sync(inputs(frame = AppleMapFrame(0.0, 0.0, 0.0, 0.0)))
        assertTrue(port.created.isEmpty())
    }
}
