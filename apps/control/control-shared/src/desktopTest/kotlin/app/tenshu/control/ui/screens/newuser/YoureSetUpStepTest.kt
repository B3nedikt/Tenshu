package app.tenshu.control.ui.screens.newuser

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlin.test.Test

/**
 * "You're set up" after "Turn on sync": verifying pops back to this page, so
 * once storage is funded it must stop saying nothing leaves the device and stop offering the same sign-in again.
 */
@OptIn(ExperimentalTestApi::class)
class YoureSetUpStepTest {

    @Test
    fun withNoAccountThePageOffersSync() = runComposeUiTest {
        setContent { Column { YoureSetUpStep(onContinue = {}, onSignIn = {}, syncFunded = false) } }
        onNodeWithText("Turn on sync").assertExists()
        onNodeWithText("Until you turn on sync", substring = true).assertExists()
    }

    @Test
    fun backFromSignInThePageSaysSyncIsOnAndOffersNoSecondSignIn() = runComposeUiTest {
        setContent { Column { YoureSetUpStep(onContinue = {}, onSignIn = {}, syncFunded = true) } }
        onNodeWithText("Turn on sync").assertDoesNotExist()
        onNodeWithText("Until you turn on sync", substring = true).assertDoesNotExist()
        onNodeWithText("so sync is on", substring = true).assertExists()
        onNodeWithText("Continue").assertExists()
    }
}
