package app.tenshu.ui.feedback

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp

/** The font scale from which a banner's button moves below its text. */
internal const val BANNER_STACKED_FONT_SCALE = 1.5f

/**
 * The inside of every full-width strip: icon, text, and an optional button.
 *
 * At a font scale of [BANNER_STACKED_FONT_SCALE] or more the button goes on its own line under
 * the text, aligned to the end. Side by side, a large-text label takes most of a phone's width
 * and squeezes the sentence into a column a word or two wide.
 *
 * The button is drawn only when both [actionLabel] and [onAction] are given.
 */
@Composable
fun BannerContent(
    text: String,
    icon: ImageVector,
    textStyle: TextStyle,
    actionLabel: String?,
    onAction: (() -> Unit)?,
) {
    val stacked = LocalDensity.current.fontScale >= BANNER_STACKED_FONT_SCALE
    val action = if (actionLabel != null && onAction != null) actionLabel to onAction else null
    val hasAction = action != null
    if (!stacked) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(imageVector = icon, contentDescription = null)
            Text(text = text, style = textStyle, modifier = Modifier.weight(1f))
            if (action != null) {
                TextButton(onClick = action.second) { Text(action.first) }
            }
        }
        return
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = if (hasAction) 0.dp else 8.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(imageVector = icon, contentDescription = null)
            Text(text = text, style = textStyle, modifier = Modifier.weight(1f))
        }
        if (action != null) {
            TextButton(onClick = action.second, modifier = Modifier.align(Alignment.End)) {
                Text(action.first)
            }
        }
    }
}
