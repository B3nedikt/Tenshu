package app.tenshu.ui.topics

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import app.tenshu.ui.resources.Res
import app.tenshu.ui.resources.settings_topic_not_in_front
import app.tenshu.ui.resources.settings_topic_old_control
import app.tenshu.ui.resources.settings_topic_open_offline_maps
import app.tenshu.ui.resources.settings_topic_other
import app.tenshu.ui.resources.settings_topic_unreachable
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import org.tenshu.core.common.app.SettingsTopic
import org.tenshu.core.common.app.SettingsTopicFailure
import org.tenshu.core.common.app.SettingsTopicOpener

const val SETTINGS_TOPIC_BUTTON_TAG = "settings_topic_button"
const val SETTINGS_TOPIC_FAILURE_TAG = "settings_topic_failure"

/**
 * A button that opens another app's setup page through a settings topic (`control-settings-topics.md`),
 * and the sentence when it did not open. Draws nothing without an [opener]: a platform that routes no
 * topic gets no button, rather than one that can only answer "open it yourself".
 *
 * ⚠ It only opens the page; the user acts there (ST-D4).
 */
@Composable
fun SettingsTopicButton(
    topic: SettingsTopic,
    label: String,
    opener: SettingsTopicOpener?,
    modifier: Modifier = Modifier,
) {
    if (opener == null) return
    val scope = rememberCoroutineScope()
    var failure by remember(topic) { mutableStateOf<SettingsTopicFailure?>(null) }
    Column(modifier) {
        TextButton(
            onClick = { scope.launch { failure = SettingsTopicFailure.of(opener.open(topic)) } },
            modifier = Modifier.testTag(SETTINGS_TOPIC_BUTTON_TAG),
        ) { Text(label) }
        failure?.let { kind ->
            Text(
                text = settingsTopicFailureText(kind),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag(SETTINGS_TOPIC_FAILURE_TAG),
            )
        }
    }
}

/** Why a page did not open, in the device's language. */
@Composable
fun settingsTopicFailureText(kind: SettingsTopicFailure): String = stringResource(
    when (kind) {
        SettingsTopicFailure.UNREACHABLE -> Res.string.settings_topic_unreachable
        SettingsTopicFailure.OLD_CONTROL -> Res.string.settings_topic_old_control
        SettingsTopicFailure.NOT_IN_FRONT -> Res.string.settings_topic_not_in_front
        SettingsTopicFailure.OTHER -> Res.string.settings_topic_other
    },
)

/**
 * "Open offline maps in Control" for [regionId], or the whole list when it is `null`
 * (`control-settings-topics.md` ST-5). ⚠ Where an app's own download failed, most often on mobile data
 * (`maps-region-delivery.md` track 5b), Control's list is the way through: it asks before using mobile
 * data, and the region is pinned at its top.
 */
@Composable
fun OpenOfflineMapsButton(
    regionId: String?,
    opener: SettingsTopicOpener?,
    modifier: Modifier = Modifier,
) {
    SettingsTopicButton(
        topic = regionId?.let { SettingsTopic.OfflineMapsRegion(it) } ?: SettingsTopic.OfflineMaps,
        label = stringResource(Res.string.settings_topic_open_offline_maps),
        opener = opener,
        modifier = modifier,
    )
}
