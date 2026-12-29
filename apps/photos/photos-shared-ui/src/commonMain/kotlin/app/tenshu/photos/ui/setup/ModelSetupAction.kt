package app.tenshu.photos.ui.setup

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
import kotlinx.coroutines.launch
import org.koin.core.context.GlobalContext
import org.tenshu.core.common.app.ControlTargetOpener
import org.tenshu.core.common.app.LaunchPerformer
import org.tenshu.core.common.app.OpenTargetResult
import org.tenshu.core.common.app.SettingsTopic
import org.tenshu.core.common.TenshuClient
import org.jetbrains.compose.resources.stringResource
import app.tenshu.photos.shared.resources.Res
import app.tenshu.photos.shared.resources.photos_model_setup_not_in_front
import app.tenshu.photos.shared.resources.photos_model_setup_old_control
import app.tenshu.photos.shared.resources.photos_model_setup_open_in_control
import app.tenshu.photos.shared.resources.photos_model_setup_other
import app.tenshu.photos.shared.resources.photos_model_setup_unreachable

/**
 * Opens a settings topic in whichever app owns it on this device (`control-settings-topics.md` ST-2).
 *
 * ⚠⚠ Bound only where Control routes topics: Android and macOS. Elsewhere nothing is bound and no
 * button is drawn, because a button that can only ever answer "open it yourself" is worse than the
 * line above it, which already says where to go.
 */
fun interface ModelSetupOpener {
    suspend fun open(topic: SettingsTopic): OpenTargetResult

    companion object {
        /** The production opener: `openTarget` through Control, with this platform's launch performer. */
        fun overControl(client: TenshuClient, performLaunch: LaunchPerformer): ModelSetupOpener {
            val opener = ControlTargetOpener(client = client, performLaunch = performLaunch)
            return ModelSetupOpener { topic -> opener.open(topic.toDataId()) }
        }
    }
}

const val MODEL_SETUP_BUTTON_TAG = "model_setup_button"
const val MODEL_SETUP_FAILURE_TAG = "model_setup_failure"

/**
 * The button under a status line that has a remedy, and the sentence when the page did not open.
 * Draws nothing when [topic] is `null` or no [ModelSetupOpener] is bound here.
 *
 * ⚠ The tap only opens the page (ST-D4); it finds out what the user did by observing the status it
 * already reads. The one place Photos asks for a download and consent is the first-run sheet's
 * Continue, through `setUpFeatures` (`photos-feature-onboarding.md` §5).
 */
@Composable
fun ModelSetupAction(
    topic: SettingsTopic?,
    modifier: Modifier = Modifier,
    opener: ModelSetupOpener? = remember { GlobalContext.getOrNull()?.getOrNull<ModelSetupOpener>() },
) {
    if (topic == null || opener == null) return
    val scope = rememberCoroutineScope()
    var failure by remember(topic) { mutableStateOf<ModelSetup.OpenFailure?>(null) }
    Column(modifier) {
        TextButton(
            onClick = { scope.launch { failure = ModelSetup.failureKind(opener.open(topic)) } },
            modifier = Modifier.testTag(MODEL_SETUP_BUTTON_TAG),
        ) { Text(stringResource(Res.string.photos_model_setup_open_in_control)) }
        failure?.let { kind ->
            Text(
                text = modelSetupFailureText(kind),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag(MODEL_SETUP_FAILURE_TAG),
            )
        }
    }
}

/** Why a page did not open, in the device's language. */
@Composable
fun modelSetupFailureText(kind: ModelSetup.OpenFailure): String = stringResource(
    when (kind) {
        ModelSetup.OpenFailure.UNREACHABLE -> Res.string.photos_model_setup_unreachable
        ModelSetup.OpenFailure.OLD_CONTROL -> Res.string.photos_model_setup_old_control
        ModelSetup.OpenFailure.NOT_IN_FRONT -> Res.string.photos_model_setup_not_in_front
        ModelSetup.OpenFailure.OTHER -> Res.string.photos_model_setup_other
    },
)
