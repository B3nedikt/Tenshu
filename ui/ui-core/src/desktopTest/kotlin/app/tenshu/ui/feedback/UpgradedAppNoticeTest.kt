package app.tenshu.ui.feedback

import androidx.compose.material3.Text
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import app.tenshu.ui.theme.TenshuTheme
import org.tenshu.ui.test.NoMotion
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class UpgradedAppNoticeTest {

    @AfterTest
    fun cleanUp() = RestartOnExit.reset()

    @Test
    fun anAppThatWasNotUpgradedShowsItsContentAlone() = runComposeUiTest(effectContext = NoMotion) {
        setContent { TenshuTheme { UpgradedAppNotice(upgraded = false, onRestart = {}) { Text("the app") } } }
        onNodeWithText("the app").assertIsDisplayed()
        onNodeWithText("Restart").assertDoesNotExist()
    }

    /** ⚠ Above the content, not in its place: what the window holds may still be needed. */
    @Test
    fun anUpgradedAppSaysSoAboveItsContent_andOffersTheRestart() = runComposeUiTest(effectContext = NoMotion) {
        var restarts = 0
        setContent { TenshuTheme { UpgradedAppNotice(upgraded = true, onRestart = { restarts++ }) { Text("the app") } } }
        onNodeWithText("This app was updated. Restart it to keep working.").assertIsDisplayed()
        onNodeWithText("the app").assertIsDisplayed()
        onNodeWithText("Restart").performClick()
        assertEquals(1, restarts)
    }

    private val launcher = Path.of("/opt/tenshu/drive/bin/TenshuDrive")

    @Test
    fun whereNothingIsWatchedTheNoticeNeverShows() = runComposeUiTest(effectContext = NoMotion) {
        setContent {
            TenshuTheme { UpgradedAppNotice(awaitUpgraded = null, onExit = {}, arm = {}, forceExit = {}) { Text("the app") } }
        }
        onNodeWithText("the app").assertIsDisplayed()
        onNodeWithText("Restart").assertDoesNotExist()
    }

    @Test
    fun theNoticeShowsOnceTheWatchReturns_andRestartArmsThatLauncherAndAsksTheAppToExit() =
        runComposeUiTest(effectContext = NoMotion) {
            val armed = mutableListOf<Path>()
            var exits = 0
            var forced = 0
            setContent {
                TenshuTheme {
                    UpgradedAppNotice(awaitUpgraded = { launcher }, onExit = { exits++ }, arm = { armed.add(it) }, forceExit = { forced++ }) {
                        Text("the app")
                    }
                }
            }
            onNodeWithText("Restart").performClick()
            assertEquals(listOf(launcher), armed)
            assertEquals(1, exits)
            assertEquals(0, forced, "the first press asks the app")
        }

    /** ⚠⚠ After an upgrade an app that refuses to quit refuses for good: its save goes through a Control that refuses it. */
    @Test
    fun aSecondPressEndsTheProcessWithoutAskingAgain() = runComposeUiTest(effectContext = NoMotion) {
        var exits = 0
        var forced = 0
        setContent {
            TenshuTheme {
                // An app that refuses: `onExit` returns and the window is still there.
                UpgradedAppNotice(awaitUpgraded = { launcher }, onExit = { exits++ }, arm = {}, forceExit = { forced++ }) { Text("the app") }
            }
        }
        onNodeWithText("Restart").performClick()
        onNodeWithText("Restart").performClick()
        assertEquals(1, exits)
        assertEquals(1, forced)
    }

    @Test
    fun theSuccessorStartsWhenTheProcessEnds_notWhenRestartIsPressed() {
        val hooks = mutableListOf<Thread>()
        val started = mutableListOf<Path>()
        RestartOnExit.arm(launcher, register = { hooks.add(it) }, startSuccessor = { started.add(it) })
        assertEquals(1, hooks.size)
        assertEquals(emptyList(), started, "nothing starts while this app may still refuse to quit")
        hooks.single().run()
        assertEquals(listOf(launcher), started)
    }

    @Test
    fun pressingRestartTwiceStartsOneSuccessor() {
        val hooks = mutableListOf<Thread>()
        repeat(2) { RestartOnExit.arm(launcher, register = { hooks.add(it) }, startSuccessor = {}) }
        assertEquals(1, hooks.size)
    }
}
