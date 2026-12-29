package app.tenshu.home.ui.screens.devices

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.tenshu.home.shared.resources.Res
import app.tenshu.home.shared.resources.home_device_color_hue
import app.tenshu.home.shared.resources.home_device_color_saturation
import app.tenshu.home.shared.resources.home_device_light_color
import app.tenshu.home.shared.resources.home_device_light_white
import app.tenshu.home.shared.resources.home_device_white_tone
import app.tenshu.ui.theme.spacing
import kotlin.math.roundToInt
import org.jetbrains.compose.resources.stringResource

/**
 * A light's white tone and colour. A light holds both and shows one, so a
 * light with both gets a switch between them, opened on the one it shows;
 * moving a slider is what changes the light, the switch alone changes nothing.
 *
 * Every slider issues on **release**, like the dim control: each change is a
 * synced command row.
 */
@Composable
internal fun LightColourControls(
    controls: DeviceControls,
    enabled: Boolean,
    onSetColorTemp: (Int) -> Unit,
    onSetColor: (hue: Int, saturation: Int) -> Unit,
) {
    if (!controls.canSetColorTemp && !controls.canSetColor) return
    // Re-opened on the side the light reports, so a change made elsewhere shows up here.
    var onColour by remember(controls.showsColor) { mutableStateOf(controls.showsColor) }
    val both = controls.canSetColorTemp && controls.canSetColor
    // The power switch sits right beside this column.
    Column(Modifier.fillMaxWidth().padding(end = MaterialTheme.spacing.s)) {
        if (both) {
            SingleChoiceSegmentedButtonRow(
                Modifier.fillMaxWidth().padding(top = MaterialTheme.spacing.xs),
            ) {
                SegmentedButton(
                    selected = !onColour,
                    onClick = { onColour = false },
                    enabled = enabled,
                    shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                ) { Text(stringResource(Res.string.home_device_light_white), maxLines = 1) }
                SegmentedButton(
                    selected = onColour,
                    onClick = { onColour = true },
                    enabled = enabled,
                    shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                ) { Text(stringResource(Res.string.home_device_light_color), maxLines = 1) }
            }
        }
        if (controls.canSetColor && (onColour || !both)) {
            ColourSliders(
                hue = controls.colorHue ?: 0,
                // A light showing a white may report that white as its colour: a
                // pale one. Picking a hue from there starts at the full colour.
                saturation = controls.colorSaturation?.takeIf { controls.showsColor } ?: FULL_SATURATION,
                enabled = enabled,
                onSetColor = onSetColor,
            )
        } else {
            WhiteToneSlider(
                mireds = controls.colorTempMireds,
                range = controls.colorTempRangeMireds,
                enabled = enabled,
                onSetColorTemp = onSetColorTemp,
            )
        }
    }
}

/** Warm on the left, cool on the right, over the tones this light can show. */
@Composable
private fun WhiteToneSlider(
    mireds: Int?,
    range: IntRange,
    enabled: Boolean,
    onSetColorTemp: (Int) -> Unit,
) {
    val span = (range.last - range.first).coerceAtLeast(1)
    // 0 = warmest. A light that has not said its tone starts in the middle.
    val reported = mireds?.let { (range.last - it.coerceIn(range.first, range.last)).toFloat() / span } ?: 0.5f
    var position by remember(reported) { mutableStateOf(reported) }
    val tones = remember(range) {
        List(TONE_STOPS) { stop -> whiteToneRgb(range.last - span * stop / (TONE_STOPS - 1)).toColor() }
    }
    GradientSlider(
        value = position,
        onValueChange = { position = it },
        onValueChangeFinished = { onSetColorTemp((range.last - position * span).roundToInt()) },
        colors = tones,
        enabled = enabled,
        label = stringResource(Res.string.home_device_white_tone),
    )
}

@Composable
private fun ColourSliders(
    hue: Int,
    saturation: Int,
    enabled: Boolean,
    onSetColor: (hue: Int, saturation: Int) -> Unit,
) {
    var huePosition by remember(hue) { mutableStateOf(hue / MAX_HUE) }
    var saturationPosition by remember(saturation) { mutableStateOf(saturation / FULL_SATURATION.toFloat()) }
    fun issue() = onSetColor(
        (huePosition * MAX_HUE).roundToInt().coerceIn(0, MAX_HUE.toInt()),
        (saturationPosition * FULL_SATURATION).roundToInt(),
    )
    GradientSlider(
        value = huePosition,
        onValueChange = { huePosition = it },
        onValueChangeFinished = ::issue,
        colors = remember { List(HUE_STOPS) { stop -> Color.hsv(MAX_HUE * stop / (HUE_STOPS - 1), 1f, 1f) } },
        enabled = enabled,
        label = stringResource(Res.string.home_device_color_hue),
    )
    // From white to the pure colour under the hue thumb.
    GradientSlider(
        value = saturationPosition,
        onValueChange = { saturationPosition = it },
        onValueChangeFinished = ::issue,
        colors = listOf(Color.White, Color.hsv(huePosition * MAX_HUE, 1f, 1f)),
        enabled = enabled,
        label = stringResource(Res.string.home_device_color_saturation),
    )
}

/**
 * A slider from 0 to 1 whose track shows what each position gives. The track
 * carries the meaning, so it is not tinted by the theme.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GradientSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
    colors: List<Color>,
    enabled: Boolean,
    label: String,
) {
    val interactionSource = remember { MutableInteractionSource() }
    Slider(
        value = value,
        onValueChange = onValueChange,
        onValueChangeFinished = onValueChangeFinished,
        enabled = enabled,
        interactionSource = interactionSource,
        thumb = { SliderDefaults.Thumb(interactionSource = interactionSource, enabled = enabled) },
        track = {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(TRACK_HEIGHT)
                    .alpha(if (enabled) 1f else DISABLED_ALPHA)
                    .clip(CircleShape)
                    .background(Brush.horizontalGradient(colors)),
            )
        },
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
    )
}

private fun ScreenRgb.toColor() = Color(red, green, blue)

private val TRACK_HEIGHT = 16.dp
private const val DISABLED_ALPHA = 0.38f
private const val TONE_STOPS = 7
private const val HUE_STOPS = 13

/** The last hue on the slider: 360 would be red again, the same as 0. */
private const val MAX_HUE = 359f
private const val FULL_SATURATION = 100
