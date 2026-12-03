package app.tenshu.ui.window

import app.tenshu.linux.LinuxEnvironment
import app.tenshu.linux.LinuxOwnLauncher
import app.tenshu.linux.LinuxPeerDecision
import kotlinx.coroutines.delay
import java.nio.file.Path

/**
 * What a packaged Linux app does once its package was upgraded under it
 * (`docs/proposals/desktop-linux-port.md` §13.2, §13.6).
 *
 * After `apt upgrade` a running app is the old build executing a file that is no longer at its path,
 * and the peer gate on the other side refuses it: a new app refuses an old Control, and a new
 * Control refuses an old app. Nothing but a restart ends that.
 *
 * - **Control** is resident and nothing on screen says it is stale, so it restarts itself.
 * - **An app** has a window with someone in front of it, so it says so and offers the restart
 *   (`UpgradedAppNotice`).
 */
object LinuxUpgrade {

    /**
     * Returns the new launcher once one has been at the install path, unchanged, for [settleMs].
     * Runs until then or until cancelled.
     *
     * ⚠⚠ The wait is for the package manager, which is still putting the app's other files in place
     * when the launcher appears: an app started that early would read the new launcher's
     * configuration against jars that are not there yet. Each change to the launcher starts the wait
     * again, and so does a launcher that is gone for a moment.
     */
    suspend fun awaitUpgradedLauncher(
        state: () -> LinuxOwnLauncher.State,
        settleMs: Long = SETTLE_MS,
        pollMs: Long = POLL_MS,
    ): Path {
        var seen: LinuxOwnLauncher.State.Replaced? = null
        var settledMs = 0L
        while (true) {
            delay(pollMs)
            val now = state()
            if (seen != null && now == seen) {
                settledMs += pollMs
                if (settledMs >= settleMs) return seen.launcher
            } else {
                seen = now as? LinuxOwnLauncher.State.Replaced
                settledMs = 0L
            }
        }
    }

    /**
     * Starts [launcher] as this process's successor. The caller makes sure this process is on its
     * way out: Control only after it released its instance lock, or the successor defers to it.
     *
     * ⚠⚠ The successor must not get this process's environment as it reads now. The launcher that
     * started this JVM put `LD_LIBRARY_PATH` into it for the runtime's sake, after the process began,
     * so no gate ever saw it on this process. Handed on, it would be in the successor's environment
     * from its first moment, and every peer would refuse it as started with a library path of
     * someone's choosing. So the names the gate refuses are taken out; the new launcher sets its own.
     *
     * @param extra set in the successor's environment on top of what it inherits.
     */
    fun startSuccessor(
        launcher: Path,
        extra: Map<String, String> = emptyMap(),
        inherited: Map<String, String>? = null,
        start: (ProcessBuilder) -> Unit = { it.start() },
    ): Boolean = runCatching {
        val builder = ProcessBuilder(launcher.toString()).inheritIO()
        // A test stands in for this process's environment; production starts from the real one.
        inherited?.let { builder.environment().apply { clear(); putAll(it) } }
        builder.environment().keys.removeAll(NOT_HANDED_ON)
        builder.environment().putAll(extra)
        start(builder)
    }.onFailure {
        System.err.println("LinuxUpgrade: could not start the upgraded app at $launcher (${it::class.simpleName}: ${it.message})")
    }.isSuccess

    /**
     * The launcher to watch, or null where there is nothing to watch: not Linux, or not started by
     * a packaged launcher (a developer run has no package that could be upgraded under it).
     */
    fun ownLauncherIfPackaged(
        osName: String = System.getProperty("os.name").orEmpty(),
        packagedAppPath: String? = System.getProperty("jpackage.app-path"),
    ): LinuxOwnLauncher? =
        if (osName.startsWith("Linux", ignoreCase = true) && packagedAppPath != null) LinuxOwnLauncher() else null

    /** What the peer gate refuses by name. The two it judges by value are the session's own and stay. */
    val NOT_HANDED_ON: Set<String> = LinuxPeerDecision.INJECTION_VARIABLES - LinuxEnvironment.VALUE_JUDGED

    /** How long the new launcher has to stay as it is before it is started. */
    const val SETTLE_MS = 20_000L

    const val POLL_MS = 5_000L
}
