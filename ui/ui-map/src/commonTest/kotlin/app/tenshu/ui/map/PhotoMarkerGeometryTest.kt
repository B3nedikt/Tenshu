package app.tenshu.ui.map

import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The photo places map's marker geometry (`photos-places-map.md` PM-1, PM-D5). */
class PhotoMarkerGeometryTest {

    private val firenze = PhotoMapCamera(centerLatitude = 43.7696, centerLongitude = 11.2558, zoom = 13.0)

    // --- projectToMap -------------------------------------------------------------------------

    @Test
    fun theCameraCentreProjectsToTheMiddleOfTheMap() {
        val p = projectToMap(firenze.centerLatitude, firenze.centerLongitude, firenze, 400.0, 300.0)
        assertEquals(200.0, p.x, 1e-9)
        assertEquals(150.0, p.y, 1e-9)
    }

    @Test
    fun eastIsRightAndNorthIsUp() {
        val east = projectToMap(firenze.centerLatitude, firenze.centerLongitude + 0.01, firenze, 400.0, 300.0)
        val north = projectToMap(firenze.centerLatitude + 0.01, firenze.centerLongitude, firenze, 400.0, 300.0)
        assertTrue(east.x > 200.0 && east.y == 150.0)
        assertTrue(north.y < 150.0 && north.x == 200.0)
    }

    @Test
    fun aDegreeOfLongitudeIsTheTileConstantScaledByZoom() {
        // One degree at zoom z is 512 * 2^z / 360 dp: the constant routeCameraFrame fits to.
        val camera = PhotoMapCamera(0.0, 0.0, 2.0)
        val p = projectToMap(0.0, 1.0, camera, 0.0, 0.0)
        assertEquals(512.0 * 2.0.pow(2.0) / 360.0, p.x, 1e-9)
    }

    @Test
    fun longitudeTakesTheShorterWayRoundTheAntimeridian() {
        val samoa = PhotoMapCamera(-13.8, -172.0, 3.0)
        val fiji = projectToMap(-17.7, 178.0, samoa, 400.0, 300.0)
        assertTrue(fiji.x < 200.0, "Fiji is 10° west of Samoa across the antimeridian, x=${fiji.x}")
        assertTrue(fiji.x > 200.0 - 512.0 * 8.0 / 360.0 * 11.0)
    }

    @Test
    fun polarLatitudesAreClampedInsteadOfDiverging() {
        val p = projectToMap(90.0, 0.0, PhotoMapCamera(0.0, 0.0, 1.0), 400.0, 300.0)
        assertTrue(p.y.isFinite())
    }

    // --- photoMarkerPlacement -----------------------------------------------------------------

    @Test
    fun aVisiblePhotoGetsTheMarkerOnIt() {
        assertEquals(PhotoMarkerPlacement.OnMap(10.0, 290.0), photoMarkerPlacement(MapScreenPoint(10.0, 290.0), 400.0, 300.0, 28.0))
    }

    @Test
    fun theSurfaceEdgeItselfCountsAsVisible() {
        assertIs<PhotoMarkerPlacement.OnMap>(photoMarkerPlacement(MapScreenPoint(400.0, 0.0), 400.0, 300.0, 28.0))
    }

    @Test
    fun aPhotoStraightEastParksOnTheRightEdgePointingRight() {
        val placement = photoMarkerPlacement(MapScreenPoint(5_000.0, 150.0), 400.0, 300.0, 28.0)
        assertEquals(PhotoMarkerPlacement.AtEdge(372.0, 150.0, 90.0), placement)
    }

    @Test
    fun theFourCardinalDirectionsPointTheRightWay() {
        fun bearing(x: Double, y: Double) =
            (photoMarkerPlacement(MapScreenPoint(x, y), 400.0, 300.0, 28.0) as PhotoMarkerPlacement.AtEdge).bearingDegrees
        assertEquals(0.0, bearing(200.0, -1_000.0), 1e-9)
        assertEquals(90.0, bearing(2_000.0, 150.0), 1e-9)
        assertEquals(180.0, bearing(200.0, 2_000.0), 1e-9)
        assertEquals(270.0, bearing(-2_000.0, 150.0), 1e-9)
    }

    @Test
    fun aDiagonalPhotoIsClampedAlongTheLineFromTheCentre() {
        // Centre (200,150); the photo at (1200,-850) is up-right at 45°. The inset rect's half-height
        // (150-28 = 122) binds before its half-width (172), so the marker sits at (322, 28).
        val placement = photoMarkerPlacement(MapScreenPoint(1_200.0, -850.0), 400.0, 300.0, 28.0)
        assertIs<PhotoMarkerPlacement.AtEdge>(placement)
        assertEquals(322.0, placement.x, 1e-9)
        assertEquals(28.0, placement.y, 1e-9)
        assertEquals(45.0, placement.bearingDegrees, 1e-9)
    }

    @Test
    fun theEdgeMarkerAlwaysStaysInsideTheInsetRectangle() {
        val inset = 28.0
        for (x in listOf(-5_000.0, -1.0, 200.0, 401.0, 9_000.0)) {
            for (y in listOf(-7_000.0, -1.0, 150.0, 301.0, 4_000.0)) {
                val placement = photoMarkerPlacement(MapScreenPoint(x, y), 400.0, 300.0, inset)
                if (placement is PhotoMarkerPlacement.AtEdge) {
                    assertTrue(placement.x in inset - 1e-9..400.0 - inset + 1e-9, "x=${placement.x} for ($x,$y)")
                    assertTrue(placement.y in inset - 1e-9..300.0 - inset + 1e-9, "y=${placement.y} for ($x,$y)")
                    // And it touches that rectangle: one axis is at its limit.
                    val onEdge = listOf(placement.x - inset, 400.0 - inset - placement.x, placement.y - inset, 300.0 - inset - placement.y)
                        .any { kotlin.math.abs(it) < 1e-9 }
                    assertTrue(onEdge, "($x,$y) -> $placement")
                }
            }
        }
    }

    @Test
    fun aSurfaceNarrowerThanTheMarkerCentresItOnThatAxis() {
        val placement = photoMarkerPlacement(MapScreenPoint(1_000.0, 20.0), 40.0, 300.0, 28.0)
        assertIs<PhotoMarkerPlacement.AtEdge>(placement)
        assertEquals(20.0, placement.x, 1e-9)
    }

    @Test
    fun nothingIsPlacedForANonFinitePointOrAnEmptySurface() {
        assertNull(photoMarkerPlacement(MapScreenPoint(Double.NaN, 1.0), 400.0, 300.0, 28.0))
        assertNull(photoMarkerPlacement(MapScreenPoint(1.0, 1.0), 0.0, 300.0, 28.0))
    }

    // --- screenBearingDegrees / panToPhoto ----------------------------------------------------

    @Test
    fun bearingsAreInTheHalfOpenCircle() {
        assertEquals(315.0, screenBearingDegrees(-1.0, -1.0), 1e-9)
        assertEquals(135.0, screenBearingDegrees(1.0, 1.0), 1e-9)
        assertEquals(0.0, screenBearingDegrees(0.0, -1.0), 1e-9)
    }

    @Test
    fun panningToAPhotoKeepsTheUsersZoom() {
        assertEquals(PhotoMapCamera(41.9, 12.49, 13.0), panToPhoto(firenze, 41.9, 12.49))
    }

    // --- the loop the scene runs: project, then place -----------------------------------------

    @Test
    fun aPhotoInRomeSeenFromFirenzeParksOnTheLowerEdgePointingSouthSouthEast() {
        val rome = projectToMap(41.9028, 12.4964, firenze, 400.0, 300.0)
        val placement = photoMarkerPlacement(rome, 400.0, 300.0, 28.0)
        assertIs<PhotoMarkerPlacement.AtEdge>(placement)
        assertEquals(272.0, placement.y, 1e-9)
        assertTrue(placement.bearingDegrees in 150.0..170.0, "bearing ${placement.bearingDegrees}")
    }
}
