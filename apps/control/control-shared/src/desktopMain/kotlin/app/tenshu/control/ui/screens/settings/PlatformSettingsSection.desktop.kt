package app.tenshu.control.ui.screens.settings

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.DesktopMac
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.automirrored.filled.Login
import androidx.compose.material.icons.filled.FolderOpen
import app.tenshu.control.bridge.ExplorerIntegration
import app.tenshu.control.bridge.ExplorerStatus
import app.tenshu.control.bridge.LinuxDriveIntegration
import app.tenshu.control.bridge.LinuxDriveStatus
import app.tenshu.control.shared.resources.settings_linux_drive_blocked_already_shown
import app.tenshu.control.shared.resources.settings_linux_drive_blocked_not_a_folder
import app.tenshu.control.shared.resources.settings_linux_drive_blocked_not_empty
import app.tenshu.control.shared.resources.settings_linux_drive_blocked_other_mount
import app.tenshu.control.shared.resources.settings_linux_drive_headline
import app.tenshu.control.shared.resources.settings_linux_drive_status_ejected
import app.tenshu.control.shared.resources.settings_linux_drive_status_on
import app.tenshu.control.shared.resources.settings_linux_drive_status_starting
import app.tenshu.control.shared.resources.settings_linux_drive_support
import app.tenshu.control.shared.resources.settings_explorer_reason_read_only
import app.tenshu.control.shared.resources.settings_explorer_reason_retrying
import app.tenshu.control.shared.resources.settings_explorer_reason_too_large
import app.tenshu.control.shared.resources.settings_explorer_status_cleaning_up
import app.tenshu.control.shared.resources.settings_explorer_status_failed_one
import app.tenshu.control.shared.resources.settings_explorer_status_failed_other
import app.tenshu.control.shared.resources.settings_explorer_status_starting
import app.tenshu.control.shared.resources.settings_explorer_status_syncing_one
import app.tenshu.control.shared.resources.settings_explorer_status_syncing_other
import app.tenshu.control.shared.resources.settings_explorer_status_unreachable
import app.tenshu.control.shared.resources.settings_explorer_status_up_to_date
import androidx.compose.runtime.collectAsState
import app.tenshu.control.shared.resources.settings_explorer_integration_headline
import app.tenshu.control.shared.resources.settings_explorer_integration_support
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import app.tenshu.control.shared.resources.settings_key_not_kept_headline
import app.tenshu.control.shared.resources.settings_key_not_kept_support
import app.tenshu.control.shared.resources.settings_key_missing_headline
import app.tenshu.control.shared.resources.settings_key_missing_support
import app.tenshu.control.shared.resources.settings_keyring_locked_headline
import app.tenshu.control.shared.resources.settings_keyring_locked_support
import app.tenshu.control.ui.screens.unlock.DeviceKeyStorage
import app.tenshu.control.ui.screens.unlock.rememberDeviceKeyStorage
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.tenshu.control.lifecycle.DesktopControlSettings
import app.tenshu.control.lifecycle.DesktopShellSupport
import app.tenshu.control.lifecycle.DesktopStartAtLoginManager
import app.tenshu.control.shared.resources.Res
import app.tenshu.control.shared.resources.settings_close_to_tray_headline
import app.tenshu.control.shared.resources.settings_close_to_tray_headline_linux
import app.tenshu.control.shared.resources.settings_close_to_tray_headline_windows
import app.tenshu.control.shared.resources.settings_close_to_tray_support
import app.tenshu.control.shared.resources.settings_close_to_tray_support_linux
import app.tenshu.control.shared.resources.settings_close_to_tray_support_windows
import app.tenshu.control.shared.resources.settings_start_at_login_approval_support
import app.tenshu.control.shared.resources.settings_start_at_login_approval_support_windows
import app.tenshu.control.shared.resources.settings_start_at_login_headline
import app.tenshu.control.shared.resources.settings_start_at_login_support
import app.tenshu.control.shared.resources.settings_start_at_login_support_linux
import app.tenshu.ui.chrome.AppListItem
import org.jetbrains.compose.resources.stringResource

/**
 * The line under the Explorer switch (X4): what the folder is doing, or `null` while it is off — then the switch
 * explains itself instead. A file that cannot be uploaded outranks "syncing": it is the one thing the user must act on.
 */
@Composable
private fun explorerStatusText(status: ExplorerStatus): String? {
    val failure = status.failures.firstOrNull()
    if (failure != null && status.state != ExplorerStatus.State.UNREACHABLE) {
        val reason = stringResource(
            when (failure.reason) {
                ExplorerStatus.Reason.TOO_LARGE -> Res.string.settings_explorer_reason_too_large
                ExplorerStatus.Reason.RETRYING -> Res.string.settings_explorer_reason_retrying
                ExplorerStatus.Reason.READ_ONLY -> Res.string.settings_explorer_reason_read_only
            },
        )
        val name = failure.relative.substringAfterLast('/')
        return if (status.failures.size == 1) {
            stringResource(Res.string.settings_explorer_status_failed_one, name, reason)
        } else {
            stringResource(Res.string.settings_explorer_status_failed_other, status.failures.size, name, reason)
        }
    }
    return when (status.state) {
        ExplorerStatus.State.OFF -> null
        ExplorerStatus.State.STARTING -> stringResource(Res.string.settings_explorer_status_starting)
        ExplorerStatus.State.UP_TO_DATE -> stringResource(Res.string.settings_explorer_status_up_to_date)
        ExplorerStatus.State.SYNCING -> if (status.pending == 1) {
            stringResource(Res.string.settings_explorer_status_syncing_one)
        } else {
            stringResource(Res.string.settings_explorer_status_syncing_other, status.pending)
        }
        ExplorerStatus.State.UNREACHABLE -> stringResource(Res.string.settings_explorer_status_unreachable)
        ExplorerStatus.State.CLEANING_UP -> stringResource(Res.string.settings_explorer_status_cleaning_up)
    }
}

/** The line under the Linux mount's switch, or `null` while it is off: then the switch explains itself. */
@Composable
private fun linuxDriveStatusText(status: LinuxDriveStatus): String? = when (status.state) {
    LinuxDriveStatus.State.OFF -> null
    LinuxDriveStatus.State.STARTING -> stringResource(Res.string.settings_linux_drive_status_starting)
    LinuxDriveStatus.State.ON -> stringResource(Res.string.settings_linux_drive_status_on, status.mountPoint)
    LinuxDriveStatus.State.EJECTED -> stringResource(Res.string.settings_linux_drive_status_ejected)
    LinuxDriveStatus.State.BLOCKED -> stringResource(
        when (status.blockedBy) {
            LinuxDriveStatus.Blocker.NOT_EMPTY, null -> Res.string.settings_linux_drive_blocked_not_empty
            LinuxDriveStatus.Blocker.OTHER_MOUNT -> Res.string.settings_linux_drive_blocked_other_mount
            LinuxDriveStatus.Blocker.ALREADY_SHOWN -> Res.string.settings_linux_drive_blocked_already_shown
            LinuxDriveStatus.Blocker.NOT_A_FOLDER -> Res.string.settings_linux_drive_blocked_not_a_folder
        },
        status.mountPoint,
    )
}

/**
 * The desktop menu-bar settings (slice 1E). Both managers are cheap, stateless
 * wrapper over the same device-local settings used by `Main.kt`. The
 * start-at-login manager selects SMAppService for MAS bundles and LaunchAgent
 * for unsandboxed development/Developer ID bundles. Local `mutableStateOf`
 * mirrors that state for the switches; there's no config-change recreation on
 * desktop, and re-entering Settings re-reads it.
 *
 * ⚠ Each switch is shown only where [DesktopShellSupport] says the OS has the feature: a
 * close-to-tray switch with no tray, or a start-at-login switch with no mechanism behind it, is a
 * promise the app cannot keep (desktop-windows-port.md §3.4).
 *
 * ⚠ Start-at-login calls run on [Dispatchers.IO], never in composition or a click handler: on Windows
 * each one starts the tray agent as a process (`WindowsStartupTask`), which can take seconds, and on
 * Linux each one reads or writes the autostart entry (`LinuxAutostartEntry`). The switch is disabled
 * while one is in flight.
 */
@Composable
actual fun PlatformSettingsSection() {
    val settings = remember { DesktopControlSettings() }
    val startAtLoginManager = remember {
        DesktopStartAtLoginManager(ProcessHandle.current().info().command().orElse(null))
    }

    var closeToTray by remember { mutableStateOf(settings.closeToTray()) }
    var startAtLogin by remember { mutableStateOf(false) }
    var startAtLoginApprovalRequired by remember { mutableStateOf(false) }
    var startAtLoginBusy by remember { mutableStateOf(true) }
    var explorer by remember { mutableStateOf(ExplorerIntegration.isEnabled()) }
    var explorerBusy by remember { mutableStateOf(false) }
    var linuxDrive by remember { mutableStateOf(LinuxDriveIntegration.isEnabled()) }
    var linuxDriveBusy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    // Registering, filling or emptying the folder is file and COM work: off the UI thread, one at a time.
    fun setExplorer(value: Boolean) {
        if (explorerBusy) return
        explorerBusy = true
        explorer = value
        scope.launch {
            try {
                // What it is now, not what was asked: a start Windows refused leaves it off.
                explorer = withContext(Dispatchers.IO) { ExplorerIntegration.setEnabled(value) }
            } finally {
                explorerBusy = false
            }
        }
    }

    // Mounting lists the realm and unmounting may wait for a program to let go: off the UI thread, one at a time.
    fun setLinuxDrive(value: Boolean) {
        if (linuxDriveBusy) return
        linuxDriveBusy = true
        linuxDrive = value
        scope.launch {
            try {
                linuxDrive = withContext(Dispatchers.IO) { LinuxDriveIntegration.setEnabled(value) }
            } finally {
                linuxDriveBusy = false
            }
        }
    }

    suspend fun readStartAtLogin() {
        val (enabled, approval) = withContext(Dispatchers.IO) {
            startAtLoginManager.isAutostartEnabled() to startAtLoginManager.isApprovalRequired()
        }
        startAtLogin = enabled
        startAtLoginApprovalRequired = approval
    }

    LaunchedEffect(startAtLoginManager) {
        readStartAtLogin()
        startAtLoginBusy = false
    }

    fun setCloseToTray(value: Boolean) {
        closeToTray = value
        settings.setCloseToTray(value)
    }

    fun setStartAtLogin(value: Boolean) {
        if (startAtLoginBusy) return
        startAtLoginBusy = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    // Re-read first: the user may have changed it in the OS's own settings since this screen opened.
                    startAtLoginManager.isAutostartEnabled()
                    if (value && startAtLoginManager.isApprovalRequired()) {
                        startAtLoginManager.openLoginItemsSettings()
                    } else if (value) {
                        startAtLoginManager.enable()
                    } else {
                        startAtLoginManager.disable()
                    }
                }
                readStartAtLogin()
            } finally {
                startAtLoginBusy = false
            }
        }
    }

    // Said first and without a switch: there is nothing to turn on here, only something to know.
    when (rememberDeviceKeyStorage()) {
        DeviceKeyStorage.SecureStorage -> Unit
        DeviceKeyStorage.MemoryOnly -> AppListItem(
            headline = stringResource(Res.string.settings_key_not_kept_headline),
            supportingText = stringResource(Res.string.settings_key_not_kept_support),
            leadingContent = { Icon(Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
        )
        DeviceKeyStorage.KeyringLocked -> AppListItem(
            headline = stringResource(Res.string.settings_keyring_locked_headline),
            supportingText = stringResource(Res.string.settings_keyring_locked_support),
            leadingContent = { Icon(Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
        )
        DeviceKeyStorage.KeyMissing -> AppListItem(
            headline = stringResource(Res.string.settings_key_missing_headline),
            supportingText = stringResource(Res.string.settings_key_missing_support),
            leadingContent = { Icon(Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
        )
    }

    val shell = DesktopShellSupport.current
    // The OS decides the wording, not how the tray is drawn: a packaged Windows Control can start at login
    // even where AWT reports no system tray.
    val osName = System.getProperty("os.name").orEmpty()
    val windows = osName.startsWith("Windows", ignoreCase = true)
    val linux = osName.startsWith("Linux", ignoreCase = true)

    // The Windows tray lives in the notification area and a Linux one in the system tray; only the
    // Mac has a menu bar. The wording and the icon follow the OS.
    if (shell.trayAvailable) AppListItem(
        headline = stringResource(
            when {
                windows -> Res.string.settings_close_to_tray_headline_windows
                linux -> Res.string.settings_close_to_tray_headline_linux
                else -> Res.string.settings_close_to_tray_headline
            },
        ),
        supportingText = stringResource(
            when {
                windows -> Res.string.settings_close_to_tray_support_windows
                linux -> Res.string.settings_close_to_tray_support_linux
                else -> Res.string.settings_close_to_tray_support
            },
        ),
        leadingContent = {
            Icon(
                when {
                    windows -> Icons.Default.DesktopWindows
                    linux -> Icons.Default.Computer
                    else -> Icons.Default.DesktopMac
                },
                contentDescription = null,
            )
        },
        trailingContent = { Switch(checked = closeToTray, onCheckedChange = ::setCloseToTray) },
        onClick = { setCloseToTray(!closeToTray) },
    )
    if (shell.startAtLoginAvailable) AppListItem(
        headline = stringResource(Res.string.settings_start_at_login_headline),
        supportingText = stringResource(
            if (startAtLoginApprovalRequired) {
                // Windows: turned off in its Settings, the one place allowed to turn it back on.
                if (windows) Res.string.settings_start_at_login_approval_support_windows
                else Res.string.settings_start_at_login_approval_support
            } else if (linux) {
                // A login start on Linux opens the window (desktop-linux-port.md §3.3), and the line says so.
                Res.string.settings_start_at_login_support_linux
            } else {
                Res.string.settings_start_at_login_support
            },
        ),
        leadingContent = { Icon(Icons.AutoMirrored.Filled.Login, contentDescription = null) },
        trailingContent = {
            Switch(checked = startAtLogin, onCheckedChange = ::setStartAtLogin, enabled = !startAtLoginBusy)
        },
        onClick = { setStartAtLogin(!startAtLogin) },
    )
    val explorerStatus by ExplorerIntegration.status.collectAsState()
    if (ExplorerIntegration.supported) AppListItem(
        headline = stringResource(Res.string.settings_explorer_integration_headline),
        supportingText = explorerStatusText(explorerStatus) ?: stringResource(Res.string.settings_explorer_integration_support),
        leadingContent = { Icon(Icons.Default.FolderOpen, contentDescription = null) },
        trailingContent = { Switch(checked = explorer, onCheckedChange = ::setExplorer, enabled = !explorerBusy) },
        onClick = { setExplorer(!explorer) },
    )
    val linuxDriveStatus by LinuxDriveIntegration.status.collectAsState()
    if (LinuxDriveIntegration.supported) AppListItem(
        headline = stringResource(Res.string.settings_linux_drive_headline),
        supportingText = linuxDriveStatusText(linuxDriveStatus) ?: stringResource(Res.string.settings_linux_drive_support),
        leadingContent = { Icon(Icons.Default.FolderOpen, contentDescription = null) },
        trailingContent = { Switch(checked = linuxDrive, onCheckedChange = ::setLinuxDrive, enabled = !linuxDriveBusy) },
        onClick = { setLinuxDrive(!linuxDrive) },
    )
}
