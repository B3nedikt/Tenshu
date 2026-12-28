package app.tenshu.ui.map

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the photo map reports when the user moves it (`photos-places-map.md` PM-3, PM-D7). */
class PhotoMapViewportTest {

    private val firenze = PhotoMapCamera(centerLatitude = 43.7696, centerLongitude = 11.2558, zoom = 13.0)

    @Test
    fun theVisibleAreaHoldsTheCameraAndItsCornersProjectToTheSurfaceCorners() {
        val area = photoMapVisibleArea(firenze, 400.0, 300.0)
        assertTrue(area.contains(firenze.centerLatitude, firenze.centerLongitude))
        assertTrue(area.west < area.east && area.south < area.north)
        // The same projection as the marker: the north-west corner lands on (0, 0), the south-east on (w, h).
        val nw = projectToMap(area.north, area.west, firenze, 400.0, 300.0)
        val se = projectToMap(area.south, area.east, firenze, 400.0, 300.0)
        assertEquals(0.0, nw.x, 1e-6)
        assertEquals(0.0, nw.y, 1e-6)
        assertEquals(400.0, se.x, 1e-6)
        assertEquals(300.0, se.y, 1e-6)
    }

    @Test
    fun aViewOverTheAntimeridianHasItsWestEdgeEastOfItsEastEdge() {
        val fiji = PhotoMapCamera(centerLatitude = -17.7, centerLongitude = 179.9, zoom = 6.0)
        val area = photoMapVisibleArea(fiji, 400.0, 300.0)
        assertTrue(area.west > area.east, "west ${area.west}, east ${area.east}")
        assertTrue(area.containsLongitude(179.9))
        assertTrue(area.containsLongitude(-179.9), "Samoa's side of the line is in view")
        assertFalse(area.containsLongitude(0.0), "the far side of the world is not")
        assertFalse(area.contains(-17.7, 120.0))
    }

    @Test
    fun aViewWiderThanTheWorldSpansEveryLongitude() {
        val area = photoMapVisibleArea(PhotoMapCamera(10.0, 30.0, 0.0), 1200.0, 600.0)
        assertEquals(-180.0, area.west)
        assertEquals(180.0, area.east)
        assertTrue(area.containsLongitude(-179.0) && area.containsLongitude(179.0))
    }

    @Test
    fun latitudesStayInsideTheMercatorSquare() {
        val area = photoMapVisibleArea(PhotoMapCamera(80.0, 0.0, 2.0), 400.0, 2000.0)
        assertTrue(area.north <= 85.06 && area.south >= -85.06, "$area")
    }

    // --- the latch -------------------------------------------------------------------------------

    @Test
    fun noCameraIsAUsersMoveUntilTheUserActs() {
        // ⚠⚠ §5: the opening camera, and the engine settling it, must never count as a move.
        val latch = PhotoMapGestureLatch()
        assertNull(latch.onCamera(firenze))
        assertNull(latch.onCamera(firenze.copy(zoom = 13.0001)))

        latch.onUserInput()
        val moved = firenze.copy(centerLongitude = 11.3)
        assertEquals(moved, latch.onCamera(moved))
        assertNull(latch.onCamera(moved), "the same camera is reported once")
        assertEquals(firenze, latch.onCamera(firenze), "a move back is a move")
    }

    /** Input that does not move the map (a click's jitter, a double click on the chrome) reports nothing. */
    @Test
    fun inputThatDoesNotMoveTheMapNeverReportsTheOpeningCamera() {
        val latch = PhotoMapGestureLatch()
        latch.onCameraSeen(firenze) // the opening camera, still settling
        latch.onUserInput() // a click, within the settle time
        assertNull(latch.onCamera(firenze), "the opening camera is never a user's move")
        val moved = firenze.copy(centerLatitude = 43.8)
        latch.onCameraSeen(moved)
        assertEquals(moved, latch.onCamera(moved))
        assertEquals(firenze, latch.onCamera(firenze), "once the user has moved, a move back is a move")
    }

    /** ⚠⚠ Before any move settles: a map reframed for new photos in between is taken from under the finger. */
    @Test
    fun theFirstInputIsToldAtOnceAndOnlyOnce() {
        var told = 0
        val latch = PhotoMapGestureLatch { told++ }
        latch.onCameraSeen(PhotoMapCamera(43.77, 11.25, 8.0))
        assertEquals(0, told, "the engine's own camera is no touch")
        latch.onUserInput()
        latch.onUserInput()
        assertEquals(1, told)
    }
}
