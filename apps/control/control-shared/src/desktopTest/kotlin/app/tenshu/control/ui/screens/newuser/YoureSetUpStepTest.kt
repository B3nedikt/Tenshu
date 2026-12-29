package app.tenshu.control.ui.screens.newuser

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import app.tenshu.control.data.CommerceProducts
import kotlin.test.Test
import kotlin.test.assertEquals

/** The two last pages of the new-user flow: the plan step in each of its faces, and "You're set up" in both of its wordings. */
@OptIn(ExperimentalTestApi::class)
class YoureSetUpStepTest {

    @Test
    fun signedOut_theStepAsksForTheAccount_saysWhatItCosts_andOffersAWayPast() = runComposeUiTest {
        val taps = mutableListOf<String>()
        setContent {
            Column {
                ChoosePlanStep(
                    state = PlanStepState.SignedOut,
                    onSignIn = { taps += "signIn" },
                    onSubscribe = { taps += it },
                    onHaveCode = { taps += "code" },
                    onSkip = { taps += "skip" },
                )
            }
        }
        onNodeWithText("Create your free account").assertExists()
        onNodeWithText("5 GB", substring = true).assertExists()
        onNodeWithText("€2.99", substring = true).assertExists()
        // No plan is offered to somebody whose plan is not known yet.
        onNodeWithText("Subscribe").assertDoesNotExist()
        // Skipping is an informed choice: the page says what it means.
        onNodeWithText("everything stays on this device", substring = true).assertExists()

        onNodeWithText("Sign in or create account").performClick()
        onNodeWithText("Have a code?").performClick()
        onNodeWithText("Not now").performClick()
        assertEquals(listOf("signIn", "code", "skip"), taps)
    }

    private fun offers(current: String?, vararg offers: String, taps: MutableList<String>): @Composable () -> Unit = {
        Column {
            ChoosePlanStep(
                state = PlanStepState.Offers(current, offers.toList()),
                onSignIn = {},
                onSubscribe = { taps += it },
                onHaveCode = {},
                onSkip = { taps += "skip" },
            )
        }
    }

    @Test
    fun aFreeAccount_seesItsPlanMarked_andBothPaidPlans() = runComposeUiTest {
        val taps = mutableListOf<String>()
        setContent(offers(CommerceProducts.FREE, CommerceProducts.BASIC, CommerceProducts.PREMIUM, taps = taps))
        onNodeWithText("Choose a plan").assertExists()
        onNodeWithText("Your plan").assertExists()

        onAllNodesWithText("Subscribe")[0].performClick()
        onAllNodesWithText("Subscribe")[1].performClick()
        onNodeWithText("Continue with Free").performClick()
        assertEquals(listOf(CommerceProducts.BASIC, CommerceProducts.PREMIUM, "skip"), taps)
    }

    @Test
    fun anAccountOnBasic_isNotOfferedBasicAgain() = runComposeUiTest {
        val taps = mutableListOf<String>()
        setContent(offers(CommerceProducts.BASIC, CommerceProducts.PREMIUM, taps = taps))
        onNodeWithText("Free").assertDoesNotExist()
        onNodeWithText("Basic").assertExists()
        onNodeWithText("Your plan").assertExists()

        onAllNodesWithText("Subscribe").assertCountEquals(1)
        onNodeWithText("Subscribe").performClick()
        onNodeWithText("Continue with Basic").performClick()
        assertEquals(listOf(CommerceProducts.PREMIUM, "skip"), taps)
    }

    @Test
    fun withoutAPlan_thePageSaysEverythingStaysHere_andOffersNothingButContinue() = runComposeUiTest {
        setContent { Column { YoureSetUpStep(onContinue = {}, syncFunded = false) } }
        onNodeWithText("Until you turn on sync", substring = true).assertExists()
        // The plan step asked already; a second ask on the way out is a nag.
        onNodeWithText("Turn on sync").assertDoesNotExist()
        onNodeWithText("Continue").assertExists()
    }

    @Test
    fun withAPlan_thePageSaysSyncIsOn() = runComposeUiTest {
        setContent { Column { YoureSetUpStep(onContinue = {}, syncFunded = true) } }
        onNodeWithText("Until you turn on sync", substring = true).assertDoesNotExist()
        onNodeWithText("so sync is on", substring = true).assertExists()
        onNodeWithText("Continue").assertExists()
    }
}
