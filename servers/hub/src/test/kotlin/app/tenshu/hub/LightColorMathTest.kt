package app.tenshu.hub

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LightColorMathTest {

    private fun hueDistance(a: Int, b: Int) = abs(a - b).mod(360).let { minOf(it, 360 - it) }

    @Test
    fun aColourSurvivesTheTripThroughXyAndBack() {
        for (hue in 0 until 360 step 15) {
            for (saturation in listOf(25, 50, 75, 100)) {
                val (x, y) = LightColorMath.hueSaturationToXy(hue, saturation)
                val (backHue, backSaturation) = assertNotNull(LightColorMath.xyToHueSaturation(x, y), "$hue/$saturation")
                assertTrue(hueDistance(hue, backHue) <= 1, "hue $hue at $saturation% came back as $backHue")
                assertTrue(abs(saturation - backSaturation) <= 1, "saturation $saturation at $hue came back as $backSaturation")
            }
        }
    }

    @Test
    fun thePrimariesLandWhereTheWideGamutPutsThem() {
        val (redX, redY) = LightColorMath.hueSaturationToXy(0, 100)
        assertEquals(0.7006, redX, 0.001)
        assertEquals(0.2993, redY, 0.001)
        val (greenX, greenY) = LightColorMath.hueSaturationToXy(120, 100)
        assertEquals(0.1724, greenX, 0.001)
        assertEquals(0.7468, greenY, 0.001)
        val (blueX, blueY) = LightColorMath.hueSaturationToXy(240, 100)
        assertEquals(0.1355, blueX, 0.001)
        assertEquals(0.0399, blueY, 0.001)
    }

    @Test
    fun noSaturationIsWhiteWhateverTheHue() {
        val white = LightColorMath.hueSaturationToXy(0, 0)
        assertEquals(white, LightColorMath.hueSaturationToXy(200, 0))
        assertEquals(0.3227, white.first, 0.001)
        assertEquals(0.3290, white.second, 0.001)
        assertEquals(0, assertNotNull(LightColorMath.xyToHueSaturation(white.first, white.second)).second)
    }

    @Test
    fun whatIsNoChromaticityIsNoColour() {
        assertNull(LightColorMath.xyToHueSaturation(0.0, 0.0), "a light that never showed a colour reports zeros")
        assertNull(LightColorMath.xyToHueSaturation(0.7, 0.6))
        assertNull(LightColorMath.xyToHueSaturation(-0.1, 0.3))
        assertNull(LightColorMath.xyToHueSaturation(Double.NaN, 0.3))
    }

    @Test
    fun aPointNoLampCanMixBecomesTheNearestOneItCan() {
        // Deep spectral green lies outside the three channels.
        val (hue, saturation) = assertNotNull(LightColorMath.xyToHueSaturation(0.08, 0.83))
        assertTrue(hue in 100..140, "hue $hue")
        assertEquals(100, saturation)
    }
}
