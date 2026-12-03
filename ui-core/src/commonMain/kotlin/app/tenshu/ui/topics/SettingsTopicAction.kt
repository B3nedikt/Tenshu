package app.tenshu.ui.topics

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import app.tenshu.ui.storage.rememberControlLauncher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import org.koin.mp.KoinPlatformTools
import org.tenshu.core.common.app.SettingsTopic
import org.tenshu.core.common.app.SettingsTopicFailure
import org.tenshu.core.common.app.SettingsTopicOpener

/**
 * A tap that opens [topic]'s page, for a banner, card or dialog whose action is a plain callback
 * (`control-settings-topics.md` ST-6). `null` when this device has no route to Control at all, so
 * the caller draws no button.
 *
 * ⚠ When the topic does not open (Control unreachable, an older Control, or a platform that routes no
 * topic) the tap still opens Control, on its home screen, through [rememberControlLauncher]. A banner
 * has no room for [SettingsTopicButton]'s sentence, and landing one tap short of the page beats a tap
 * that does nothing (CO-D7). ⚠ So where there is no plain launch to fall back to (desktop, or Control
 * not installed) there is no button: a failed topic would otherwise leave a silent tap.
 *
 * ⚠⚠ The open runs in [taps], not the caller's composition: the caller is often a dialog that closes
 * on the same tap, which would cancel the open before Control answered or the ticket was fired.
 */
@Composable
fun rememberSettingsTopicAction(topic: SettingsTopic): (() -> Unit)? {
    val opener = remember { KoinPlatformTools.defaultContext().getOrNull()?.getOrNull<SettingsTopicOpener>() }
    val fallback = rememberControlLauncher()
    return remember(opener, topic, fallback) { settingsTopicAction(opener, topic, fallback, taps) }
}

/** Control → Services, where storage is set up. */
@Composable
fun rememberStorageSetupAction(): (() -> Unit)? = rememberSettingsTopicAction(SettingsTopic.Storage)

/** Outlives any one screen; each open is bounded by `openTarget` and the launch ticket's own wait. */
private val taps: CoroutineScope by lazy { MainScope() }

/** The decision under [rememberSettingsTopicAction], split out to be tested without a platform. */
internal fun settingsTopicAction(
    opener: SettingsTopicOpener?,
    topic: SettingsTopic,
    fallback: (() -> Unit)?,
    scope: CoroutineScope,
): (() -> Unit)? {
    if (opener == null || fallback == null) return fallback
    return {
        scope.launch {
            if (SettingsTopicFailure.of(opener.open(topic)) != null) fallback()
        }
    }
}
