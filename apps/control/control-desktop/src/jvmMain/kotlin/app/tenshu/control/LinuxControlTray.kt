package app.tenshu.control

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import app.tenshu.control.bridge.ControlSyncState
import app.tenshu.control.bridge.recentEvents
import app.tenshu.control.data.SyncPauseState
import app.tenshu.control.lifecycle.WindowController
import app.tenshu.control.bridge.FeatureSetupNoticeTexts
import app.tenshu.control.lifecycle.sni.LinuxDesktopNotifier
import app.tenshu.control.lifecycle.sni.LinuxStatusNotifierTray
import app.tenshu.control.notifications.FeatureSetupNoticeBoard
import app.tenshu.control.lifecycle.sni.TrayStatus
import app.tenshu.control.lifecycle.sni.TrayStatusPoller
import app.tenshu.control.lifecycle.sni.showWindowWhenTrayHostIsGone
import app.tenshu.control.lifecycle.sni.trayEventText
import app.tenshu.ui.layout.appIconImage
import java.awt.image.BufferedImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.koin.core.Koin

/**
 * Control's tray icon on Linux (`desktop-linux-port.md` §3.4): the in-process counterpart of the
 * macOS Swift `tray-agent` and of [WindowsControlTray], with the same three actions calling the
 * same objects: [WindowController] for open and quit, the Koin [SyncPauseState] single for pause.
 * Above the actions the menu carries what the other trays show in their flyout: the sync state and
 * the newest events, read from the bridge's own sources in [koin].
 *
 * ⚠ Compose only where `DesktopShellSupport.current.statusNotifierTray`. The icon is taken down
 * when this leaves the composition, i.e. when `exitApplication()` ends `application { }`.
 *
 * ⚠⚠ The caller must consult the returned tray's `hosted` before hiding the window: a tray host
 * can leave while Control runs. When it has stayed away, this brings a hidden window back by itself.
 * ⚠⚠ Not at once: GNOME's tray host is away for as long as the screen is blank or locked, and a
 * window shown for that would be on screen after every lock (`showWindowWhenTrayHostIsGone`).
 *
 * @param onOpen show, de-minimise and raise the window. ⚠ On Ubuntu a single left click opens the
 *   menu and only a double click reaches this through the icon, so the menu carries it too.
 */
@Composable
internal fun rememberLinuxControlTray(
    windowController: WindowController,
    syncPauseState: SyncPauseState,
    koin: Koin,
    onOpen: () -> Unit,
): LinuxStatusNotifierTray {
    val tray = remember {
        LinuxStatusNotifierTray(
            onOpen = onOpen,
            onTogglePause = { syncPauseState.setPaused(!syncPauseState.isPaused()) },
            onQuit = windowController::requestQuit,
            appIcon = ::appIconAtLeast,
        )
    }
    val paused by syncPauseState.paused.collectAsState()
    // Off the UI thread: connecting and registering are blocking calls on the session bus.
    LaunchedEffect(tray) {
        withContext(Dispatchers.IO) {
            tray.start(syncPauseState.isPaused())
            // The switch may have moved while the item was being published; [start] took its argument first.
            tray.setPaused(syncPauseState.isPaused())
        }
        // ⚠⚠ A host that was on the bus at startup can still refuse the item, or leave later. A
        // hidden window would then have no way back, so it is shown, once the host has stayed away
        // with the screen in use. `collectLatest` drops the wait the moment the host is back.
        showWindowWhenTrayHostIsGone(
            hosted = tray.hosted,
            shieldUp = { withContext(Dispatchers.IO) { tray.screenShieldUp() } },
            retry = { withContext(Dispatchers.IO) { tray.registerIfUnhosted() } },
            show = { windowController.showIfHidden() },
        )
    }
    LaunchedEffect(tray, paused) { withContext(Dispatchers.IO) { tray.setPaused(paused) } }
    // The state line and the recent events, read where the other two trays read them (the bridge's
    // own sources) and at their pace. ⚠ Polled, like theirs: the menu can be a poll behind. Keyed on
    // [paused] as well, so a click on Pause re-reads at once and the state line never contradicts
    // the row beneath it for a whole interval.
    val poller = remember {
        var source: ControlSyncState? = null
        TrayStatusPoller {
            // Built on the first read that can, not once: a graph that is not ready yet is retried.
            source = source ?: runCatching { ControlSyncState(koin) }.getOrNull()
            trayStatus(koin, source)
        }
    }
    LaunchedEffect(tray, paused) {
        while (isActive) {
            val status = withContext(Dispatchers.IO) { poller.poll(TRAY_READ_TIMEOUT_MS) }
            // ⚠ Not set from inside the read's own block: that block cannot be cancelled, so after
            // a click on Pause it would write the state from before the click over the newer one.
            ensureActive()
            withContext(Dispatchers.IO) { tray.setStatus(status) }
            delay(TRAY_POLL_MS)
        }
    }
    DisposableEffect(tray) { onDispose { tray.close() } }
    return tray
}

/**
 * OB-D6 on Linux (`photos-feature-onboarding.md` §25): an app that turned features on is said as a
 * desktop notification, read from the board at the tray's pace.
 *
 * ⚠⚠ Composed on **every** Linux desktop, not only where a tray host drew the icon: a notification
 * server is a separate service, present on plain GNOME where no tray host is.
 * ⚠ A notice whose post failed (no notification server yet at login, a lost bus) is tried again at the
 * next tick: it is marked said only once posted.
 */
@Composable
internal fun LinuxFeatureSetupNotices(koin: Koin, onOpen: () -> Unit) {
    val notifier = remember { LinuxDesktopNotifier(onOpen = onOpen) }
    val noticeTexts = remember { FeatureSetupNoticeTexts() }
    LaunchedEffect(notifier) {
        while (isActive) {
            val board = runCatching { koin.getOrNull<FeatureSetupNoticeBoard>() }.getOrNull()
            val fresh = board?.let { noticeTexts.fresh(it.current()) }.orEmpty()
            if (fresh.isNotEmpty()) {
                withContext(Dispatchers.IO) {
                    fresh.forEach { if (notifier.post(it.notificationKey, it.title, it.body)) noticeTexts.said(it) }
                }
            }
            delay(TRAY_POLL_MS)
        }
    }
    DisposableEffect(notifier) { onDispose { notifier.close() } }
}

/**
 * What the menu shows above its actions. A read that throws leaves the line it cannot fill empty;
 * one that hangs is bounded by the caller ([TrayStatusPoller]).
 */
private fun trayStatus(koin: Koin, source: ControlSyncState?): TrayStatus = TrayStatus(
    state = runCatching { source?.read()?.get("state") as? String }.getOrNull(),
    recent = runCatching { recentEvents(koin, TrayStatus.MAX_RECENT).map(::trayEventText) }.getOrDefault(emptyList()),
)

/** The macOS agent's poll interval. */
private const val TRAY_POLL_MS = 10_000L

/** The Windows agent's bridge timeout: how long one read may take before the menu shows nothing. */
private const val TRAY_READ_TIMEOUT_MS = 15_000L

/** The app's icon at the smallest shipped size that covers [size] px, or null when the app ships none. */
private fun appIconAtLeast(size: Int): BufferedImage? =
    (SHIPPED_ICON_SIZES.firstOrNull { it >= size } ?: SHIPPED_ICON_SIZES.last()).let { appIconImage(it) }

/** A subset of the sizes `appIconImage` documents, enough for any panel height. */
private val SHIPPED_ICON_SIZES = listOf(24, 32, 48, 64)

/** Only a hidden window: `show()` also raises, and a host leaving must not pull a visible Control to the front. */
private fun WindowController.showIfHidden() {
    if (!visible.value) show()
}
