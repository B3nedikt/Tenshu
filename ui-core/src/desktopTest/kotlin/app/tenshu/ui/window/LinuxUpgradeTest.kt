package app.tenshu.ui.window

import app.tenshu.linux.LinuxOwnLauncher.State
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LinuxUpgradeTest {

    private val launcher = Path.of("/opt/tenshu/control/bin/TenshuControl")
    private fun replaced(identity: String) = State.Replaced(launcher, identity)

    /** Answers [states] in turn, then the last one for good. */
    private fun sequence(vararg states: State): () -> State {
        var next = 0
        return { states[minOf(next++, states.size - 1)] }
    }

    @Test
    fun aLauncherThatStaysCurrentNeverRestarts() = runTest {
        val waiting = async { LinuxUpgrade.awaitUpgradedLauncher({ State.Current }, settleMs = 20, pollMs = 5) }
        advanceTimeBy(10_000)
        assertFalse(waiting.isCompleted)
        waiting.cancel()
    }

    /** First seen at 10 ms, by the second poll, and unchanged for 20 ms at 30 ms. */
    @Test
    fun aNewLauncherIsReturnedOnceItHasStayedUnchangedForTheSettleTime() = runTest {
        val waiting = async {
            LinuxUpgrade.awaitUpgradedLauncher(sequence(State.Current, replaced("a")), settleMs = 20, pollMs = 5)
        }
        advanceTimeBy(29)
        runCurrent()
        assertFalse(waiting.isCompleted, "still settling at ${currentTime} ms")
        advanceTimeBy(2)
        assertEquals(launcher, waiting.await())
    }

    @Test
    fun aLauncherWrittenAgainStartsTheWaitAgain() = runTest {
        val states = sequence(replaced("a"), replaced("a"), replaced("a"), replaced("b"))
        val waiting = async { LinuxUpgrade.awaitUpgradedLauncher(states, settleMs = 20, pollMs = 5) }
        // "b" is first seen at 20 ms and has settled at 40 ms; "a" alone would have at 25 ms.
        advanceTimeBy(39)
        runCurrent()
        assertFalse(waiting.isCompleted)
        advanceTimeBy(2)
        assertTrue(waiting.isCompleted)
    }

    @Test
    fun aLauncherThatIsGoneForAMomentStartsTheWaitAgain() = runTest {
        val states = sequence(replaced("a"), replaced("a"), replaced("a"), State.Removed, replaced("a"))
        val waiting = async { LinuxUpgrade.awaitUpgradedLauncher(states, settleMs = 20, pollMs = 5) }
        // Seen again at 25 ms, settled at 45 ms.
        advanceTimeBy(44)
        runCurrent()
        assertFalse(waiting.isCompleted)
        advanceTimeBy(2)
        assertTrue(waiting.isCompleted)
    }

    @Test
    fun aRemovedPackageNeverRestarts() = runTest {
        val waiting = async { LinuxUpgrade.awaitUpgradedLauncher({ State.Removed }, settleMs = 20, pollMs = 5) }
        advanceTimeBy(10_000)
        assertFalse(waiting.isCompleted)
        waiting.cancel()
    }

    @Test
    fun theSuccessorIsTheNewLauncher_withWhatTheCallerAdds() {
        var started: ProcessBuilder? = null
        assertTrue(LinuxUpgrade.startSuccessor(launcher, extra = mapOf("TENSHU_CONTROL_START_HIDDEN" to "true"), start = { started = it }))
        assertEquals(listOf(launcher.toString()), started?.command())
        assertEquals("true", started?.environment()?.get("TENSHU_CONTROL_START_HIDDEN"))
    }

    /**
     * ⚠⚠ The launcher sets `LD_LIBRARY_PATH` inside the running process. A successor that inherited
     * it would be refused by every app's gate.
     */
    @Test
    fun theSuccessorIsNotHandedWhatTheGateRefuses() {
        var started: ProcessBuilder? = null
        val start: (ProcessBuilder) -> Unit = { builder ->
            // As if this process's environment held them: ProcessBuilder starts from a copy of it.
            started = builder
        }
        val withInjection = ProcessBuilder("x").apply {
            environment()["LD_LIBRARY_PATH"] = "/opt/tenshu/control/lib/app"
            environment()["JAVA_TOOL_OPTIONS"] = "-Dx=1"
            environment()["GTK_MODULES"] = "gail:atk-bridge"
            environment()["HOME"] = "/home/u"
        }.environment()
        assertTrue(LinuxUpgrade.startSuccessor(launcher, extra = mapOf("ADDED" to "1"), inherited = withInjection, start = start))
        val environment = started!!.environment()
        assertFalse("LD_LIBRARY_PATH" in environment)
        assertFalse("JAVA_TOOL_OPTIONS" in environment)
        assertEquals("gail:atk-bridge", environment["GTK_MODULES"], "the session's own, judged by value")
        assertEquals("/home/u", environment["HOME"])
        assertEquals("1", environment["ADDED"])
    }

    @Test
    fun onlyAPackagedLinuxAppHasALauncherToWatch() {
        assertTrue(LinuxUpgrade.ownLauncherIfPackaged(osName = "Linux", packagedAppPath = "/opt/tenshu/drive/bin/TenshuDrive") != null)
        assertTrue(LinuxUpgrade.ownLauncherIfPackaged(osName = "Linux", packagedAppPath = null) == null, "a developer run")
        assertTrue(LinuxUpgrade.ownLauncherIfPackaged(osName = "Mac OS X", packagedAppPath = "/Applications/TenshuDrive.app") == null)
    }

    @Test
    fun aSuccessorThatCannotBeStartedIsReported_notThrown() {
        assertFalse(LinuxUpgrade.startSuccessor(launcher, start = { error("no such file") }))
    }
}
