package app.tenshu.home.ui.screens.devices

import kotlin.math.ln
import kotlin.math.pow

/** Red, green and blue, each `0`..`1`. */
data class ScreenRgb(val red: Float, val green: Float, val blue: Float)

/**
 * How a white of [mireds] looks on a screen: amber at the warm end, bluish at
 * the cool one. For drawing the white-tone control with the tones the light
 * can actually show; nothing is sent to a light from here.
 *
 * The usual curve fit to the black-body colours, good to a few percent
 * between 1 000 K and 40 000 K.
 */
fun whiteToneRgb(mireds: Int): ScreenRgb {
    val hundredsOfKelvin = (10_000.0 / mireds.coerceIn(25, 1000)).coerceIn(10.0, 400.0)
    val red = if (hundredsOfKelvin <= 66) 255.0 else 329.698727446 * (hundredsOfKelvin - 60).pow(-0.1332047592)
    val green = if (hundredsOfKelvin <= 66) {
        99.4708025861 * ln(hundredsOfKelvin) - 161.1195681661
    } else {
        288.1221695283 * (hundredsOfKelvin - 60).pow(-0.0755148492)
    }
    val blue = when {
        hundredsOfKelvin >= 66 -> 255.0
        hundredsOfKelvin <= 19 -> 0.0
        else -> 138.5177312231 * ln(hundredsOfKelvin - 10) - 305.0447927307
    }
    fun channel(value: Double) = (value.coerceIn(0.0, 255.0) / 255.0).toFloat()
    return ScreenRgb(channel(red), channel(green), channel(blue))
}
