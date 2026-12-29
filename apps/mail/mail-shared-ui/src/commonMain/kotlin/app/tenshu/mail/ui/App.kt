package app.tenshu.mail.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import app.tenshu.mail.shared.resources.*
import app.tenshu.reachability.ControlReachability
import app.tenshu.reachability.SuiteSyncProblem
import app.tenshu.reachability.UnreachableReason
import app.tenshu.reachability.UpdateTarget
import app.tenshu.ui.feedback.appControlBlockedLabel
import app.tenshu.ui.feedback.AppControlCheckingGate
import app.tenshu.ui.feedback.AppControlUnavailableWall
import app.tenshu.ui.feedback.ControlBannerAction
import app.tenshu.ui.feedback.ErrorBanner
import app.tenshu.ui.feedback.SuiteSyncBanner
import app.tenshu.ui.feedback.rememberSuiteSyncProblem
import app.tenshu.ui.feedback.appControlCheckingLabel
import app.tenshu.ui.feedback.controlBannerIcon
import app.tenshu.ui.feedback.rememberControlBannerAction
import app.tenshu.ui.launch.AnnounceAtLaunch
import app.tenshu.ui.storage.ControlInstallRoute
import app.tenshu.ui.storage.rememberControlInstallRoute
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import org.koin.core.context.GlobalContext
import org.tenshu.core.common.TenshuClient
import org.tenshu.storage.client.status
import org.tenshu.storage.client.storageService
import org.tenshu.storage.common.evaluateRealmStorage
import org.tenshu.sync.client.syncConnectivity
import org.tenshu.sync.client.syncService

/**
 * The Mail app: the Control-reachability gates every Tenshu app has, the suite's sync banner,
 * then the mailbox.
 *
 * @param exitRequested the window is being closed. The app calls [onExit] once nothing unsaved is
 *   left, or [onExitRefused] if an open composer could not save, and stays open.
 */
@Composable
fun App(
    reachability: ControlReachability = koinInject(),
    exitRequested: Boolean = false,
    onExit: () -> Unit = {},
    onExitRefused: () -> Unit = {},
) {
    // Resolving the client is what announces Mail's schema to Control.
    AnnounceAtLaunch { GlobalContext.get().get<TenshuClient>() }

    val reason by reachability.reason.collectAsState()
    // Behind a gate there is no composer, so nothing to save.
    val gated = reason == UnreachableReason.Checking || reason == UnreachableReason.NotSetUp || reason == UnreachableReason.NotInstalled
    LaunchedEffect(exitRequested, gated) { if (exitRequested && gated) onExit() }

    if (reason == UnreachableReason.Checking) {
        AppControlCheckingGate(onRetry = reachability::recheck)
        return
    }
    if (reason == UnreachableReason.NotSetUp) {
        val action = rememberControlBannerAction(reason)
        AppControlUnavailableWall(
            title = stringResource(Res.string.mail_control_wall_title),
            body = stringResource(Res.string.mail_control_not_set_up),
            icon = controlBannerIcon(reason),
            actionLabel = action?.let { stringResource(Res.string.mail_control_open_action) },
            onAction = action?.onClick,
        )
        return
    }
    if (reason == UnreachableReason.NotInstalled) {
        val route = rememberControlInstallRoute()
        val action = rememberControlBannerAction(reason, route)
        AppControlUnavailableWall(
            title = stringResource(Res.string.mail_control_wall_title),
            body = notInstalledText(route),
            actionLabel = action?.let { stringResource(Res.string.mail_control_get_action) },
            onAction = action?.onClick,
        )
        return
    }

    val client: TenshuClient = koinInject()
    val storageStatus by remember(client) { client.storageService.status() }.collectAsState(null)
    val storage = evaluateRealmStorage(
        hasStorage = storageStatus?.hasStorage?.get(),
        usedBytes = storageStatus?.usedBytes?.get() ?: 0L,
        limitBytes = storageStatus?.limitBytes?.get() ?: 0L,
    )
    val connectivity = remember(client) { client.syncService.syncConnectivity() }
    // One banner at a time, the suite's order: Control first, then the plan, then storage.
    val problem = rememberSuiteSyncProblem(reason, storage, connectivity)

    MailSurface {
        Column(Modifier.fillMaxSize()) {
            (problem as? SuiteSyncProblem.Control)?.reason?.let { ControlBanner(it) }
            SuiteSyncBanner(problem = problem, controlBanner = {})
            Box(Modifier.weight(1f).fillMaxWidth()) {
                MailScreen(exitRequested = exitRequested, onExit = onExit, onExitRefused = onExitRefused)
            }
        }
    }
}

/**
 * What every Mail pane is drawn on. ⚠ The surface is what gives the panes the theme's background
 * and text colour: without it the window keeps its own default and the theme's text is drawn on
 * it unreadably, which is how the app first came up (`MailScreenTest`).
 */
@Composable
fun MailSurface(content: @Composable () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize(), content = content)
}

@Composable
private fun ControlBanner(reason: UnreachableReason) {
    val route = rememberControlInstallRoute()
    val action = rememberControlBannerAction(reason, route)
    ErrorBanner(
        text = when (reason) {
            is UnreachableReason.Skew -> stringResource(
                when (reason.update) {
                    UpdateTarget.CONTROL -> Res.string.mail_skew_update_control
                    UpdateTarget.THIS_APP -> Res.string.mail_skew_update_this_app
                    UpdateTarget.BOTH -> Res.string.mail_skew_update_both
                }
            )
            is UnreachableReason.Fenced -> stringResource(
                when (reason.update) {
                    UpdateTarget.CONTROL -> Res.string.mail_fenced_update_control
                    UpdateTarget.THIS_APP -> Res.string.mail_fenced_update_this_app
                    UpdateTarget.BOTH -> Res.string.mail_fenced_update_both
                    null -> Res.string.mail_fenced_update_unknown
                }
            )
            is UnreachableReason.Held -> stringResource(
                when (reason.update) {
                    UpdateTarget.CONTROL -> Res.string.mail_held_update_control
                    UpdateTarget.THIS_APP -> Res.string.mail_held_update_this_app
                    UpdateTarget.BOTH -> Res.string.mail_held_update_both
                    null -> Res.string.mail_held_update_unknown
                }
            )
            UnreachableReason.Checking -> appControlCheckingLabel()
            UnreachableReason.NotSetUp -> stringResource(Res.string.mail_control_not_set_up)
            UnreachableReason.NotInstalled -> notInstalledText(route)
            UnreachableReason.Blocked -> appControlBlockedLabel()
            UnreachableReason.Transport -> stringResource(Res.string.mail_control_unreachable)
        },
        icon = controlBannerIcon(reason),
        actionLabel = action?.let {
            stringResource(
                when (it.kind) {
                    ControlBannerAction.Kind.OPEN_CONTROL -> Res.string.mail_control_open_action
                    ControlBannerAction.Kind.GET_CONTROL -> Res.string.mail_control_get_action
                    ControlBannerAction.Kind.UPDATE -> Res.string.mail_update_action
                }
            )
        },
        onAction = action?.onClick,
    )
}

@Composable
private fun notInstalledText(route: ControlInstallRoute): String = stringResource(
    when (route) {
        is ControlInstallRoute.Store -> Res.string.mail_control_not_installed
        ControlInstallRoute.NotPublishedYet -> Res.string.mail_control_not_installed_unpublished
        ControlInstallRoute.SameChannelAsThisApp -> Res.string.mail_control_not_installed_other_channel
    }
)
