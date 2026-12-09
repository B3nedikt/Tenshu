package app.tenshu.ui.map.desktop

import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.tan
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MacPinchGestureTest {

    private fun worldDp(latitude: Double, longitude: Double, zoom: Double): Pair<Double, Double> {
        val world = 512.0 * 2.0.pow(zoom)
        val radians = latitude * PI / 180.0
        return ((longitude + 180.0) / 360.0 * world) to ((1.0 - ln(tan(PI / 4.0 + radians / 2.0)) / PI) / 2.0 * world)
    }

    @Test
    fun thePlaceUnderTheCursorStaysUnderIt() {
        val before = worldDp(43.77, 11.25, 13.0)
        val anchorWorld = (before.first + 200.0) / 2.0.pow(13.0) to (before.second - 120.0) / 2.0.pow(13.0)

        val pinched = pinchedCamera(43.77, 11.25, 13.0, 0.5, 200.0, -120.0, 22.0)

        assertTrue(pinched.zoom > 13.0)
        val after = worldDp(pinched.latitude, pinched.longitude, pinched.zoom)
        val scale = 2.0.pow(pinched.zoom)
        assertTrue(abs((after.first + 200.0) / scale - anchorWorld.first) < 1e-6)
        assertTrue(abs((after.second - 120.0) / scale - anchorWorld.second) < 1e-6)
    }

    @Test
    fun pinchingOutZoomsOutAndZoomStaysInRange() {
        assertTrue(pinchedCamera(43.77, 11.25, 13.0, -0.5, 0.0, 0.0, 22.0).zoom < 13.0)
        assertEquals(22.0, pinchedCamera(43.77, 11.25, 21.9, 5.0, 0.0, 0.0, 22.0).zoom)
        assertEquals(0.0, pinchedCamera(43.77, 11.25, 0.1, -0.99, 0.0, 0.0, 22.0).zoom)
    }

    /** Runs the real JDK listener type, so a renamed method or a missing export fails here. */
    @Test
    fun aRealMagnificationEventReachesTheCallback() {
        assumeTrue("needs macOS: AppKit magnification events", System.getProperty("os.name").startsWith("Mac"))
        var received: Double? = null
        val listener = MacPinchGesture.magnificationListener { received = it }
        val eventType = Class.forName("com.apple.eawt.event.MagnificationEvent")
        val event = eventType.getDeclaredConstructor(Double::class.java).apply { isAccessible = true }.newInstance(0.25)

        Class.forName("com.apple.eawt.event.MagnificationListener").getMethod("magnify", eventType).invoke(listener, event)

        assertEquals(0.25, received)
    }

    /** Without the export the listener fails quietly, and pinch just stops working. */
    @Test
    fun everyMapAppExportsTheGesturePackage() {
        listOf("fit", "maps", "timeline").forEach { app ->
            val build = File("../../apps/$app/$app-desktop/build.gradle.kts").readText()
            assertTrue("java.desktop/com.apple.eawt.event=ALL-UNNAMED" in build, app)
        }
    }
}
