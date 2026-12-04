package app.tenshu.ui.storage

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.tenshu.ui.resources.Res
import app.tenshu.ui.resources.realm_storage_full_text
import app.tenshu.ui.resources.realm_storage_no_plan_text
import app.tenshu.ui.resources.realm_storage_setup_action
import app.tenshu.ui.resources.suite_sync_manage_storage
import org.jetbrains.compose.resources.stringResource
import org.tenshu.storage.common.RealmStorageState
import org.tenshu.storage.common.formatStorageBytes

/**
 * The shared "your realm cannot sync" strip, for any app — the surface half of
 * [RealmStorageState].
 *
 * Renders **nothing** for [RealmStorageState.Ok], so a caller can place it unconditionally above
 * its nav host the way Fit / Timeline / Maps already place [app.tenshu.ui.feedback.ErrorBanner].
 *
 * ⚠ **The caller supplies the text.** Apps other than Drive pass none of their own: they mount
 * [RealmStorageStrip], which words it from `:ui-core`'s catalogue. Drive keeps its own sentences,
 * which speak of files.
 *
 * ⚠ [onManageStorage] is a plain lambda: a Compose app passes `rememberStorageSetupAction()`, an iOS
 * app passes [openControlServices].
 *
 * ⚠ Pass `onManageStorage = null` where no route to Control exists (Control not installed; desktop
 * has no launch path). The banner then states the situation without offering a button that
 * does nothing, which is worse than no button.
 */
@Composable
fun RealmStorageBanner(
    state: RealmStorageState,
    text: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onManageStorage: (() -> Unit)? = null,
) {
    if (state is RealmStorageState.Ok) return

    // `errorContainer` for [Full] and `secondaryContainer` for [NoPlan], on the distinction
    // ErrorBanner's KDoc already draws: error tone means "nothing can load or save". NoPlan is the
    // quieter one on purpose — the app is fully usable, the data is safe, it simply is not leaving
    // the device yet. Shouting about it on every screen of an unfunded realm would be the loudest
    // possible way to say "you have not paid".
    val isError = state is RealmStorageState.Full
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = if (isError) MaterialTheme.colorScheme.errorContainer
        else MaterialTheme.colorScheme.secondaryContainer,
        contentColor = if (isError) MaterialTheme.colorScheme.onErrorContainer
        else MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = if (isError) Icons.Default.Warning else Icons.Default.CloudOff,
                contentDescription = null,
            )
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            if (actionLabel != null && onManageStorage != null) {
                TextButton(onClick = onManageStorage) { Text(actionLabel) }
            }
        }
    }
}

/**
 * The storage strip with the suite's own words: what every app except Drive shows, and the default
 * [app.tenshu.ui.feedback.SuiteSyncBanner] mounts.
 *
 * ⚠⚠ One copy, here. Eight apps used to carry this composable and its two sentences each, and the
 * German had already drifted three ways before a wording change had to be made eight times. The
 * copy names no app, so no app has anything of its own to say in it.
 *
 * ⚠ The action is omitted where there is no route to Control (not installed; Windows): the strip
 * then states the situation without offering a dead button.
 */
@Composable
fun RealmStorageStrip(
    state: RealmStorageState,
    modifier: Modifier = Modifier,
) {
    if (state is RealmStorageState.Ok) return

    val manage = app.tenshu.ui.topics.rememberStorageSetupAction()
    RealmStorageBanner(
        state = state,
        text = when (state) {
            is RealmStorageState.Full -> stringResource(
                Res.string.realm_storage_full_text,
                formatStorageBytes(state.usedBytes),
                formatStorageBytes(state.limitBytes),
            )
            else -> stringResource(Res.string.realm_storage_no_plan_text)
        },
        modifier = modifier,
        actionLabel = manage?.let {
            // ⚠ The button must say what the sentence says: there is nothing to *manage* on a realm
            // that has no plan yet.
            stringResource(
                if (state is RealmStorageState.Full) Res.string.suite_sync_manage_storage
                else Res.string.realm_storage_setup_action,
            )
        },
        onManageStorage = manage,
    )
}
