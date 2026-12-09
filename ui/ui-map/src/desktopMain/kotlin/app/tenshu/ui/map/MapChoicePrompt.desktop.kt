package app.tenshu.ui.map

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.tenshu.macos.MacMapSnapshotter
import app.tenshu.ui.map.resources.Res
import app.tenshu.ui.map.resources.map_choice_apple_benefit
import app.tenshu.ui.map.resources.map_choice_apple_body
import app.tenshu.ui.map.resources.map_choice_apple_title
import app.tenshu.ui.map.resources.map_choice_footer
import app.tenshu.ui.map.resources.map_choice_later
import app.tenshu.ui.map.resources.map_choice_tenshu_benefit
import app.tenshu.ui.map.resources.map_choice_tenshu_body
import app.tenshu.ui.map.resources.map_choice_tenshu_title
import app.tenshu.ui.map.resources.map_choice_title
import app.tenshu.ui.theme.spacing
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

const val MAP_CHOICE_TENSHU_TAG = "map_choice_tenshu"
const val MAP_CHOICE_APPLE_TAG = "map_choice_apple"
const val MAP_CHOICE_LATER_TAG = "map_choice_later"

/**
 * Desktop `actual`: asked on macOS only, gated like [MapRendererSetting] on the helper being present,
 * so a Mac that cannot draw Apple Maps is never offered it. Windows never asks.
 */
@Composable
actual fun MapChoicePrompt(appName: String, modifier: Modifier) {
    if (DesktopMapRendererControl.choiceAsked || !appleMapsElectable()) return
    MapChoiceCard(appName = appName, onAnswer = DesktopMapRendererControl::answerChoice, modifier = modifier)
}

actual fun appleMapsElectable(): Boolean = MacMapSnapshotter.isAvailable()

@Composable
actual fun appleMapsDrawHere(): Boolean = DesktopMapRendererControl.usesAppleMaps && appleMapsElectable()

/**
 * The question itself, apart from its gate and store so it can be tested.
 *
 * ⚠⚠ **No nudge** (§7a): two options of equal size and weight, built by one function so they cannot
 * drift apart, nothing preselected, no recommended badge. [onAnswer] takes `true` for Apple Maps,
 * `false` for Tenshu Maps and `null` for *Decide later*.
 */
@Composable
internal fun MapChoiceCard(appName: String, onAnswer: (Boolean?) -> Unit, modifier: Modifier = Modifier) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.medium,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(MaterialTheme.spacing.l),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.m),
        ) {
            Text(stringResource(Res.string.map_choice_title, appName), style = MaterialTheme.typography.titleMedium)
            MapChoiceOption(
                title = Res.string.map_choice_tenshu_title,
                benefit = Res.string.map_choice_tenshu_benefit,
                body = Res.string.map_choice_tenshu_body,
                tag = MAP_CHOICE_TENSHU_TAG,
                onClick = { onAnswer(false) },
            )
            MapChoiceOption(
                title = Res.string.map_choice_apple_title,
                benefit = Res.string.map_choice_apple_benefit,
                body = Res.string.map_choice_apple_body,
                tag = MAP_CHOICE_APPLE_TAG,
                onClick = { onAnswer(true) },
            )
            Text(
                stringResource(Res.string.map_choice_footer),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = { onAnswer(null) }, modifier = Modifier.testTag(MAP_CHOICE_LATER_TAG)) {
                Text(stringResource(Res.string.map_choice_later))
            }
        }
    }
}

@Composable
private fun MapChoiceOption(
    title: StringResource,
    benefit: StringResource,
    body: StringResource,
    tag: String,
    onClick: () -> Unit,
) {
    OutlinedCard(
        onClick = onClick,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        modifier = Modifier.fillMaxWidth().testTag(tag),
    ) {
        Column(
            modifier = Modifier.padding(MaterialTheme.spacing.m),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.xs),
        ) {
            Text(stringResource(title), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text(stringResource(benefit), style = MaterialTheme.typography.bodyMedium, fontStyle = FontStyle.Italic)
            Text(
                stringResource(body),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
