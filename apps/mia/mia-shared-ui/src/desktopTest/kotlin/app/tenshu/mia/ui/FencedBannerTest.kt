package app.tenshu.mia.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.runComposeUiTest
import app.tenshu.reachability.UnreachableReason
import app.tenshu.reachability.UpdateTarget
import app.tenshu.ui.theme.TenshuTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Mia's fence strip (`mia-query-layer.md` §29): which binary it names follows who hosts the runtime.
 *
 * ⚠⚠ On Android and desktop Control hosts it, so the common sentence names **Control**, never Mia:
 * "update Mia" there would leave the user stuck after doing it. With no host declared it names
 * nothing rather than guess.
 */
@OptIn(ExperimentalTestApi::class)
class FencedBannerTest {

    private fun shows(reason: UnreachableReason, text: String) = runComposeUiTest {
        setContent { TenshuTheme { FencedBanner(reason) } }
        waitForIdle()
        assertEquals(1, onAllNodesWithText(text, substring = true).fetchSemanticsNodes().size, text)
    }

    @Test
    fun eachHostNamesItsOwnBinary() {
        shows(UnreachableReason.Fenced(UpdateTarget.CONTROL), "Updating Tenshu Control fixes it.")
        shows(UnreachableReason.Fenced(UpdateTarget.THIS_APP), "Updating Mia fixes it.")
        shows(UnreachableReason.Fenced(UpdateTarget.BOTH), "Updating Mia and Tenshu Control fixes it.")
        shows(UnreachableReason.Fenced(null), "Updating Tenshu on this device fixes it.")
    }

    /** A hold has its own sentence, and names the same binary a fence would. */
    @Test
    fun aHeldServiceSaysPartIsWaitingAndNamesTheHost() {
        val waiting = "Some of your data on this device is waiting for an update"
        shows(UnreachableReason.Held(UpdateTarget.CONTROL), waiting)
        shows(UnreachableReason.Held(UpdateTarget.CONTROL), "Updating Tenshu Control fixes it.")
        shows(UnreachableReason.Held(UpdateTarget.THIS_APP), "Updating Mia fixes it.")
        shows(UnreachableReason.Held(UpdateTarget.BOTH), "Updating Mia and Tenshu Control fixes it.")
        shows(UnreachableReason.Held(null), "Updating Tenshu on this device fixes it.")
    }

    /** Only `Fenced` and `Held` belong in Mia's strip; the other Control verdicts are walls or transient. */
    @Test
    fun anyOtherReasonDrawsNothing() = runComposeUiTest {
        setContent { TenshuTheme { FencedBanner(UnreachableReason.NotSetUp) } }
        waitForIdle()
        assertTrue(onAllNodesWithText("fixes it", substring = true).fetchSemanticsNodes().isEmpty())
    }
}
