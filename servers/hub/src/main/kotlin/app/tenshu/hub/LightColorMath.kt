package app.tenshu.hub

import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The two ways a light states a colour: hue and saturation, and CIE 1931 xy
 * chromaticity. Our commands and rows speak the first
 * (`DeviceCommand.VERB_SET_COLOR`); many lights speak only the second.
 *
 * Brightness is on neither side: it is the light's level. The primaries are
 * wide-gamut D65 ones. A bridge converts both ways with this object, so a
 * colour reads back as the one sent, unless the light could not show it and
 * reports the nearest one it can.
 */
object LightColorMath {

    /** [hue] in degrees and [saturation] in percent → xy. */
    fun hueSaturationToXy(hue: Int, saturation: Int): Pair<Double, Double> {
        val s = saturation.coerceIn(0, 100) / 100.0
        val sector = hue.mod(360) / 60.0
        val rise = s * (1 - kotlin.math.abs(sector.mod(2.0) - 1))
        // Full brightness: the strongest channel is 1, the weakest 1 - s.
        val (r, g, b) = when (sector.toInt()) {
            0 -> Triple(1.0, 1 - s + rise, 1 - s)
            1 -> Triple(1 - s + rise, 1.0, 1 - s)
            2 -> Triple(1 - s, 1.0, 1 - s + rise)
            3 -> Triple(1 - s, 1 - s + rise, 1.0)
            4 -> Triple(1 - s + rise, 1 - s, 1.0)
            else -> Triple(1.0, 1 - s, 1 - s + rise)
        }
        fun linear(channel: Double) = if (channel > 0.04045) ((channel + 0.055) / 1.055).pow(2.4) else channel / 12.92
        val lr = linear(r)
        val lg = linear(g)
        val lb = linear(b)
        val x = lr * 0.664511 + lg * 0.154324 + lb * 0.162028
        val y = lr * 0.283881 + lg * 0.668433 + lb * 0.047685
        val z = lr * 0.000088 + lg * 0.072310 + lb * 0.986039
        val sum = x + y + z
        return x / sum to y / sum
    }

    /**
     * xy → hue in degrees (`0`..`359`) and saturation in percent, or `null`
     * when [x] and [y] are no chromaticity (a light that has never shown a
     * colour reports zeros).
     */
    fun xyToHueSaturation(x: Double, y: Double): Pair<Int, Int>? {
        if (x.isNaN() || y.isNaN() || x < 0.0 || y <= 0.0 || x + y > 1.0) return null
        val bigX = x / y
        val bigZ = (1 - x - y) / y
        // A point outside what three channels can mix has a negative one: the nearest mix has none of it.
        val lr = (bigX * 1.656492 - 0.354851 - bigZ * 0.255038).coerceAtLeast(0.0)
        val lg = (-bigX * 0.707196 + 1.655397 + bigZ * 0.036152).coerceAtLeast(0.0)
        val lb = (bigX * 0.051713 - 0.121364 + bigZ * 1.011530).coerceAtLeast(0.0)
        val peak = maxOf(lr, lg, lb)
        if (peak <= 0.0) return null
        fun display(channel: Double): Double {
            val scaled = channel / peak
            return if (scaled <= 0.0031308) 12.92 * scaled else 1.055 * scaled.pow(1 / 2.4) - 0.055
        }
        val r = display(lr)
        val g = display(lg)
        val b = display(lb)
        val high = maxOf(r, g, b)
        val spread = high - minOf(r, g, b)
        if (high <= 0.0) return null
        val hue = when {
            spread == 0.0 -> 0.0
            high == r -> 60 * ((g - b) / spread).mod(6.0)
            high == g -> 60 * ((b - r) / spread + 2)
            else -> 60 * ((r - g) / spread + 4)
        }
        return hue.roundToInt().mod(360) to (spread / high * 100).roundToInt().coerceIn(0, 100)
    }
}
