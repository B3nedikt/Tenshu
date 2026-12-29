package app.tenshu.ui.feedback

import app.tenshu.ui.layout.WindowHeightSizeClass
import app.tenshu.ui.layout.LocalWindowHeightSizeClass
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.derivedStateOf
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import app.tenshu.reachability.SuiteSyncProblem
import app.tenshu.reachability.UnreachableReason
import app.tenshu.reachability.evaluateSuiteSyncProblem
import app.tenshu.reachability.withOfflineDelay
import kotlinx.coroutines.flow.Flow
import app.tenshu.ui.resources.Res
import app.tenshu.ui.resources.suite_sync_device_unrecognized
import app.tenshu.ui.resources.suite_sync_locked
import app.tenshu.ui.resources.suite_sync_locked_action
import app.tenshu.ui.resources.suite_sync_manage_storage
import app.tenshu.ui.resources.suite_sync_needs_attention
import app.tenshu.ui.resources.suite_sync_offline
import app.tenshu.ui.resources.suite_sync_open_control
import app.tenshu.ui.resources.suite_sync_storage_full
import app.tenshu.ui.storage.RealmStorageStrip
import app.tenshu.ui.storage.rememberControlLauncher
import app.tenshu.ui.topics.rememberStorageSetupAction
import org.jetbrains.compose.resources.stringResource
import org.tenshu.storage.common.RealmStorageState

/**
 * The one sync strip an app shows at the top (`suite-sync-status.md` SS-1) — the surface half of
 * [SuiteSyncProblem].
 *
 * ⚠⚠ **One at a time.** Apps used to stack their Control banner above their storage banner; this
 * draws exactly the strip [problem] names and nothing for [SuiteSyncProblem.None].
 *
 * ⚠ The Control strip stays **the app's own** ([controlBanner]): its copy names the app and its
 * install and update routes. The storage strip names no app, so [storageBanner] defaults to the
 * suite's [RealmStorageStrip]; only Drive, which words storage as files, passes its own. What is new is the health half — locked, device not recognised, needs attention, offline —
 * which until now only Drive could say, so a phone the relay had stopped accepting showed Photos as
 * a grid of grey tiles with nothing on screen saying why.
 *
 * It steps aside while the keyboard is up on a phone held sideways: at large text the strip takes
 * all the room the keyboard leaves, and the field being typed in is out of sight.
 *
 * ⚠ Actions open Control where acting there fixes it, and are omitted where no route exists (ADR
 * 0025: a button that does nothing is worse than none). [SuiteSyncProblem.Offline] has none: it
 * recovers by itself.
 */
@Composable
fun SuiteSyncBanner(
    problem: SuiteSyncProblem,
    controlBanner: @Composable (UnreachableReason) -> Unit,
    modifier: Modifier = Modifier,
    storageBanner: @Composable (RealmStorageState) -> Unit = { RealmStorageStrip(it) },
) {
    if (typingOnAShortWindow()) return
    when (problem) {
        SuiteSyncProblem.None -> Unit
        is SuiteSyncProblem.Control -> controlBanner(problem.reason)
        SuiteSyncProblem.NoPlan -> storageBanner(RealmStorageState.NoPlan)
        is SuiteSyncProblem.StorageFull -> {
            val figures = problem.state
            if (figures != null) {
                storageBanner(figures)
            } else {
                // The relay's own `507` before the storage row caught up: no figures to show.
                HealthStrip(
                    text = stringResource(Res.string.suite_sync_storage_full),
                    icon = Icons.Default.Warning,
                    error = true,
                    actionLabel = stringResource(Res.string.suite_sync_manage_storage),
                    onAction = rememberStorageSetupAction(),
                    modifier = modifier,
                )
            }
        }
        SuiteSyncProblem.Locked -> HealthStrip(
            text = stringResource(Res.string.suite_sync_locked),
            icon = Icons.Default.Lock,
            error = false,
            actionLabel = stringResource(Res.string.suite_sync_locked_action),
            onAction = rememberControlLauncher(),
            modifier = modifier,
        )
        SuiteSyncProblem.DeviceUnrecognized -> HealthStrip(
            text = stringResource(Res.string.suite_sync_device_unrecognized),
            icon = Icons.Default.Warning,
            error = true,
            actionLabel = stringResource(Res.string.suite_sync_open_control),
            onAction = rememberControlLauncher(),
            modifier = modifier,
        )
        SuiteSyncProblem.NeedsAttention -> HealthStrip(
            text = stringResource(Res.string.suite_sync_needs_attention),
            icon = Icons.Default.Warning,
            error = true,
            actionLabel = stringResource(Res.string.suite_sync_open_control),
            onAction = rememberControlLauncher(),
            modifier = modifier,
        )
        SuiteSyncProblem.Offline -> HealthStrip(
            text = stringResource(Res.string.suite_sync_offline),
            icon = Icons.Default.CloudOff,
            error = false,
            actionLabel = null,
            onAction = null,
            modifier = modifier,
        )
    }
}

@Composable
private fun typingOnAShortWindow(): Boolean {
    val ime = WindowInsets.ime
    val density = LocalDensity.current
    // Derived: the keyboard slides in over many frames, and only the first and last change this.
    val keyboardUp by remember(ime, density) { derivedStateOf { ime.getBottom(density) > 0 } }
    return keyboardUp && LocalWindowHeightSizeClass.current == WindowHeightSizeClass.Compact
}

/**
 * The strip [SuiteSyncBanner] should show, from the app's Control verdict, its storage state and
 * Control's sync-health `connectivity` stream.
 *
 * ⚠ The stream is the app's to build (`client.syncService.syncHealth().map { it?.connectivity?.get() }`)
 * because `:ui-core` holds no service client. Pass the same instance across recompositions —
 * `remember` it — or the offline delay restarts on every one.
 */
@Composable
fun rememberSuiteSyncProblem(
    reason: UnreachableReason?,
    storage: RealmStorageState,
    connectivity: Flow<String?>,
): SuiteSyncProblem {
    val delayed = remember(connectivity) { connectivity.withOfflineDelay() }
    val current by delayed.collectAsState(initial = null)
    return evaluateSuiteSyncProblem(reason, current, storage)
}

/**
 * ⚠ `errorContainer` only where nothing syncs and waiting will not fix it (device not recognised,
 * storage full, needs attention), `secondaryContainer` where the user's next unlock or the network
 * coming back does — `ErrorBanner`'s own distinction.
 */
@Composable
private fun HealthStrip(
    text: String,
    icon: ImageVector,
    error: Boolean,
    actionLabel: String?,
    onAction: (() -> Unit)?,
    modifier: Modifier,
) {
    if (error) {
        ErrorBanner(text = text, modifier = modifier, icon = icon, actionLabel = actionLabel, onAction = onAction)
        return
    }
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        BannerContent(
            text = text,
            icon = icon,
            textStyle = MaterialTheme.typography.bodySmall,
            actionLabel = actionLabel,
            onAction = onAction,
        )
    }
}
