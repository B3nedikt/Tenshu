package app.tenshu.control.ui.screens.home

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import org.tenshu.ui.test.NoMotion

class SignInEndedBannerTest {

    @get:Rule
    val composeTestRule = createComposeRule(NoMotion)

    @Test
    fun namesTheAccount_andOffersSignInAndDismiss() {
        var signIns = 0
        var dismissals = 0
        composeTestRule.setContent {
            SignInEndedContent("ada@example.com", onSignIn = { signIns += 1 }, onDismiss = { dismissals += 1 })
        }

        // Another address would open another account, so the notice names the one that ended.
        composeTestRule.onNodeWithText("ada@example.com", substring = true).assertIsDisplayed()

        composeTestRule.onNodeWithText("Sign in").performClick()
        assertEquals(1 to 0, signIns to dismissals)
        composeTestRule.onNodeWithText("Dismiss").performClick()
        assertEquals(1 to 1, signIns to dismissals)
    }
}
