package app.tenshu.ui.feedback

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import app.tenshu.ui.resources.Res
import app.tenshu.ui.resources.app_updated_notice
import app.tenshu.ui.resources.app_updated_restart
import app.tenshu.ui.window.LinuxUpgrade
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource
import java.nio.file.Path
import kotlin.system.exitProcess

/**
 * Wraps a desktop app's whole window content and, once the app's package was upgraded under it,
 * says so above that content and offers the restart (`docs/proposals/desktop-linux-port.md` §13.6).
 *
 * Without it an app that ran through `apt upgrade` only shows that it cannot reach Control, which
 * is true and useless: the new Control refuses the old app, and no amount of waiting or opening
 * Control changes that.
 *
 * ⚠ A line above the content, never a wall in place of it. The person may have something in the
 * window they still need to read or copy out, and the app goes on showing what it already has.
 *
 * ⚠⚠ The restart goes through [onExit], the app's own way out, and the new app starts only as this
 * process ends. An app may refuse to quit (Mail, with something unsent), and after an upgrade it
 * refuses for good: saving goes through Control, and the new Control refuses this app. So a second
 * press does not ask again. It ends the process, with what was on screen left for the person to
 * have copied out in between.
 *
 * A no-op everywhere but in a packaged Linux app.
 *
 * @param onExit ends this app the way closing its window does.
 */
@Composable
fun UpgradedAppNotice(onExit: () -> Unit, content: @Composable () -> Unit) {
    val ownLauncher = remember { LinuxUpgrade.ownLauncherIfPackaged() }
    UpgradedAppNotice(
        awaitUpgraded = ownLauncher?.let { launcher ->
            // Reads this process's /proc entry and the install directory: never on the UI thread.
            { withContext(Dispatchers.IO) { LinuxUpgrade.awaitUpgradedLauncher(launcher::state) } }
        },
        onExit = onExit,
        arm = { RestartOnExit.arm(it) },
        forceExit = { exitProcess(0) },
        content = content,
    )
}

/**
 * The same with its edges open, for tests.
 *
 * @param awaitUpgraded returns the new launcher once there is one; null where nothing is watched.
 * @param arm makes [it] start when this process ends.
 * @param forceExit ends the process without asking the app.
 */
@Composable
internal fun UpgradedAppNotice(
    awaitUpgraded: (suspend () -> Path)?,
    onExit: () -> Unit,
    arm: (Path) -> Unit,
    forceExit: () -> Unit,
    content: @Composable () -> Unit,
) {
    val upgraded by produceState<Path?>(initialValue = null, awaitUpgraded) {
        if (awaitUpgraded != null) value = awaitUpgraded()
    }
    var asked by remember { mutableStateOf(false) }
    UpgradedAppNotice(
        upgraded = upgraded != null,
        onRestart = {
            val launcher = upgraded ?: return@UpgradedAppNotice
            arm(launcher)
            if (asked) {
                forceExit()
            } else {
                asked = true
                onExit()
            }
        },
        content = content,
    )
}

/** The layout alone, for tests and previews: the notice shows when [upgraded]. */
@Composable
fun UpgradedAppNotice(upgraded: Boolean, onRestart: () -> Unit, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        if (upgraded) {
            ErrorBanner(
                text = stringResource(Res.string.app_updated_notice),
                icon = Icons.Default.RestartAlt,
                actionLabel = stringResource(Res.string.app_updated_restart),
                onAction = onRestart,
            )
        }
        Box(Modifier.weight(1f).fillMaxWidth()) { content() }
    }
}

/**
 * Starts the upgraded app when this process ends, however it ends from here on.
 *
 * ⚠ A shutdown hook and not a call before the exit: an app that refuses to quit would otherwise be
 * running twice.
 */
internal object RestartOnExit {

    private var armed: Thread? = null

    /** Idempotent: pressing Restart twice starts one successor. */
    @Synchronized
    fun arm(
        launcher: Path,
        register: (Thread) -> Unit = Runtime.getRuntime()::addShutdownHook,
        startSuccessor: (Path) -> Unit = { LinuxUpgrade.startSuccessor(it) },
    ) {
        if (armed != null) return
        val hook = Thread({ startSuccessor(launcher) }, "restart-upgraded-app")
        register(hook)
        armed = hook
    }

    @Synchronized
    internal fun reset() {
        armed = null
    }
}
