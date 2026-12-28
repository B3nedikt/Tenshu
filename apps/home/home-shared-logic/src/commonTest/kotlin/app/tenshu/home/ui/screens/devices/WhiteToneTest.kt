package app.tenshu.home.ui.screens.devices

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WhiteToneTest {

    @Test
    fun warmIsAmberAndCoolIsBluish() {
        val warm = whiteToneRgb(500) // 2000 K
        assertEquals(1f, warm.red)
        assertTrue(warm.green in 0.45f..0.65f, "green ${warm.green}")
        assertTrue(warm.blue < 0.2f, "blue ${warm.blue}")

        val cool = whiteToneRgb(100) // 10 000 K
        assertEquals(1f, cool.blue)
        assertTrue(cool.red < cool.green && cool.green < cool.blue, "$cool")
    }

    @Test
    fun daylightIsCloseToWhiteAndBlueGrowsAsTheToneCools() {
        val daylight = whiteToneRgb(153) // 6500 K
        assertTrue(daylight.red > 0.95f && daylight.green > 0.95f && daylight.blue > 0.95f, "$daylight")

        val blues = listOf(500, 370, 250, 200, 153).map { whiteToneRgb(it).blue }
        assertEquals(blues.sorted(), blues, "warm to cool")
    }

    @Test
    fun nonsenseStaysInRange() {
        for (mireds in listOf(-5, 0, 1, 5000)) {
            val tone = whiteToneRgb(mireds)
            assertTrue(listOf(tone.red, tone.green, tone.blue).all { it in 0f..1f }, "$mireds: $tone")
        }
    }
}
