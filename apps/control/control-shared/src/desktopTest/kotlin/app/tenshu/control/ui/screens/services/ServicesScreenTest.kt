package app.tenshu.control.ui.screens.services

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.tenshu.control.data.BillingPeriod
import app.tenshu.control.data.CommerceProducts
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import app.tenshu.control.data.PublisherAccount
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.tenshu.ui.test.NoMotion

/**
 * The Services card after CE-4: **one** card, whose numbers always come from the synced
 * entitlement and whose actions depend on whether this device holds a commerce session.
 */
class ServicesScreenTest {

    @get:Rule
    val composeTestRule = createComposeRule(NoMotion)

    private val oneGib = 1L * 1024 * 1024 * 1024

    private fun storage(
        used: Long = 34L * 1024 * 1024,
        limit: Long = oneGib,
        plan: SyncedPlanTier = SyncedPlanTier.Free,
    ) = SyncedStorage(usedBytes = used, limitBytes = limit, plan = plan)

    private fun email(address: String = "test@example.com") =
        PublisherAccount.IdentityMethod.Email(address)

    @Test
    fun emptyState_showsSignUpCta() {
        var signUpClicks = 0
        composeTestRule.setContent {
            ServicesScreenContent(
                cardState = ServicesCardState.EMPTY,
                onSignUp = { signUpClicks += 1 },
                onGetMoreStorage = {},
                onDisconnect = {},
            )
        }

        composeTestRule.onNodeWithText("Tenshu Storage").assertIsDisplayed()
        composeTestRule.onNodeWithText("Not signed in on this device", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithText("Sign in or create an account").performClick()
        assertEquals(1, signUpClicks)
    }

    private fun periodCard(period: BillingPeriod?, now: Long = 0) {
        composeTestRule.setContent {
            ServicesScreenContent(
                cardState = ServicesCardState(storage = storage(plan = SyncedPlanTier.Basic), identity = email()),
                onSignUp = {},
                onGetMoreStorage = {},
                onDisconnect = {},
                planPeriod = period,
                nowMs = now,
            )
        }
    }

    @Test
    fun aPlanThatRenews_saysWhen() {
        periodCard(BillingPeriod("Stripe", JAN_17_2027, renews = true, productId = PLAN))
        composeTestRule.onNodeWithTag(PLAN_PERIOD_TAG).assertTextContains("Renews on", substring = true)
        composeTestRule.onNodeWithTag(PLAN_PERIOD_TAG).assertTextContains("2027", substring = true)
    }

    @Test
    fun aPlanThatRenews_saysWhatTheNextPeriodCosts() {
        periodCard(BillingPeriod("Stripe", JAN_17_2027, true, PLAN, renewalPriceMicros = 2_990_000, renewalCurrency = "EUR"))
        composeTestRule.onNodeWithTag(PLAN_PERIOD_TAG).assertTextEquals(
            "Renews on ${formatPlanPeriodDate(JAN_17_2027, withTime = false)} for ${formatPlanPrice(2_990_000, "EUR")}",
        )
    }

    @Test
    fun aPrice_isWrittenAsAnAmountOfItsCurrency() {
        val euros = formatPlanPrice(2_990_000, "EUR")
        assertEquals(true, euros.contains("2") && euros.contains("99") && (euros.contains("€") || euros.contains("EUR")))
        // A code the platform does not know is still shown, beside the number.
        assertEquals("2.99 ZZZ", formatPlanPrice(2_990_000, "ZZZ"))
        // No decimals where the currency has none.
        assertEquals(true, formatPlanPrice(500_000_000, "JPY").contains("500"))
    }

    @Test
    fun aCancelledPlan_saysWhenItEnds() {
        periodCard(BillingPeriod("Google", JAN_17_2027, renews = false, productId = PLAN))
        composeTestRule.onNodeWithTag(PLAN_PERIOD_TAG).assertTextContains("Ends on", substring = true)
    }

    /** ⚠ Not "Ends on": the rail could not be asked, and the plan may well renew. */
    @Test
    fun whenTheRailCouldNotBeAsked_itOnlySaysWhatIsPaid() {
        periodCard(BillingPeriod("Stripe", JAN_17_2027, renews = null, productId = PLAN))
        composeTestRule.onNodeWithTag(PLAN_PERIOD_TAG).assertTextContains("Paid until", substring = true)
    }

    @Test
    fun anAppleBilledPlan_saysWhereToManageIt() {
        periodCard(BillingPeriod("Apple", JAN_17_2027, renews = true, productId = PLAN))
        composeTestRule.onNodeWithTag(PLAN_BILLED_ELSEWHERE_TAG).assertTextContains("Apple", substring = true)
    }

    /** ⚠ The button is hidden on who bills alone, so the line must not wait for a date that fits the plan shown. */
    @Test
    fun anAppleBilledPlan_saysSo_evenWhenItsDateIsNotShown() {
        periodCard(BillingPeriod("Apple", JAN_17_2027, renews = true, productId = "tenshu.drive.premium"), now = JAN_17_2027 + HOUR)
        composeTestRule.onNodeWithTag(PLAN_PERIOD_TAG).assertDoesNotExist()
        composeTestRule.onNodeWithTag(PLAN_BILLED_ELSEWHERE_TAG).assertTextContains("Apple", substring = true)
    }

    @Test
    fun aGoogleBilledPlan_hasNoSuchLine() {
        periodCard(BillingPeriod("Google", JAN_17_2027, renews = true, productId = PLAN))
        composeTestRule.onNodeWithTag(PLAN_BILLED_ELSEWHERE_TAG).assertDoesNotExist()
    }

    @Test
    fun aStripeBilledPlan_hasNoSuchLine() {
        periodCard(BillingPeriod("Stripe", JAN_17_2027, renews = true, productId = PLAN))
        composeTestRule.onNodeWithTag(PLAN_BILLED_ELSEWHERE_TAG).assertDoesNotExist()
    }

    @Test
    fun aPlanWithoutAnEnd_hasNoRow() {
        periodCard(BillingPeriod("Free", periodEnd = null, renews = null))
        composeTestRule.onNodeWithTag(PLAN_PERIOD_TAG).assertDoesNotExist()
    }

    /** The store's test plans run for minutes: a day alone would read as "already over". */
    @Test
    fun anEndWithinADay_namesTheTime() {
        val day = formatPlanPeriodDate(JAN_17_2027, withTime = false)
        val dayAndTime = formatPlanPeriodDate(JAN_17_2027, withTime = true)
        assertEquals(true, dayAndTime.length > day.length)

        periodCard(BillingPeriod("Apple", JAN_17_2027, renews = true, productId = PLAN), now = JAN_17_2027 - HOUR)
        composeTestRule.onNodeWithTag(PLAN_PERIOD_TAG).assertTextContains(dayAndTime, substring = true)
    }

    @Test
    fun anEndFurtherOff_namesTheDayAlone() {
        periodCard(BillingPeriod("Apple", JAN_17_2027, renews = true, productId = PLAN), now = JAN_17_2027 - 25 * HOUR)
        composeTestRule.onNodeWithTag(PLAN_PERIOD_TAG)
            .assertTextEquals("Renews on " + formatPlanPeriodDate(JAN_17_2027, withTime = false))
    }

    @Test
    fun aDateThatHasPassed_hasNoRow() {
        periodCard(BillingPeriod("Stripe", JAN_17_2027, renews = true, productId = PLAN), now = JAN_17_2027 + 1)
        composeTestRule.onNodeWithTag(PLAN_PERIOD_TAG).assertDoesNotExist()
    }

    @Test
    fun aDateOfAnotherPlanThanTheOneShown_hasNoRow() {
        periodCard(BillingPeriod("Stripe", JAN_17_2027, renews = true, productId = "some.other.plan"))
        composeTestRule.onNodeWithTag(PLAN_PERIOD_TAG).assertDoesNotExist()
    }

    @Test
    fun signedIn_showsSyncedPlanStorageAndIdentity() {
        composeTestRule.setContent {
            ServicesScreenContent(
                cardState = ServicesCardState(storage = storage(), identity = email()),
                onSignUp = {},
                onGetMoreStorage = {},
                onDisconnect = {},
            )
        }

        composeTestRule.onNodeWithText("Plan: Free").assertIsDisplayed()
        composeTestRule.onNodeWithText("34 MB of 1 GB used").assertIsDisplayed()
        composeTestRule.onNodeWithText("Verified with test@example.com").assertIsDisplayed()
    }

    @Test
    fun signingInDoesNotChangeTheFiguresOnScreen() {
        // ⚠⚠ The CE-4 regression as a rendering test. Before, a signed-in device rendered the
        // local account's hardcoded literals and the correct synced card was suppressed entirely —
        // so this exact storage, with and without an identity, produced different numbers.
        val paid = storage(used = 3L * oneGib, limit = 2L * 1024 * oneGib, plan = SyncedPlanTier.Premium)

        composeTestRule.setContent {
            ServicesScreenContent(
                cardState = ServicesCardState(storage = paid, identity = email()),
                onSignUp = {},
                onGetMoreStorage = {},
                onDisconnect = {},
            )
        }

        composeTestRule.onNodeWithText("Plan: Premium").assertIsDisplayed()
        composeTestRule.onNodeWithText("3 GB of 2 TB used").assertIsDisplayed()
    }

    @Test
    fun syncedOnly_showsPlanAndSignInToManage_withoutSignUpOrIdentity() {
        // 2nd device (D11): no local session, but the synced entitlement reports the real plan.
        var signInClicks = 0
        composeTestRule.setContent {
            ServicesScreenContent(
                cardState = ServicesCardState(storage = storage(), identity = null),
                onSignUp = {},
                onSignIn = { signInClicks += 1 },
                onGetMoreStorage = {},
                onDisconnect = {},
            )
        }

        composeTestRule.onNodeWithText("Tenshu Storage").assertIsDisplayed()
        composeTestRule.onNodeWithText("Plan: Free").assertIsDisplayed()
        composeTestRule.onNodeWithText("34 MB of 1 GB used").assertIsDisplayed()
        // Billing/identity actions stay behind the per-device sign-in; the figures never were.
        composeTestRule.onNodeWithText("Sign in or create an account").assertDoesNotExist()
        composeTestRule.onNodeWithText("Disconnect").assertDoesNotExist()
        composeTestRule.onNodeWithText("Sign in to manage").performClick()
        assertEquals(1, signInClicks)
    }

    @Test
    fun syncedOnly_paidTier_namesTheTier() {
        composeTestRule.setContent {
            ServicesScreenContent(
                cardState = ServicesCardState(
                    storage = storage(used = 0L, limit = 2L * 1024 * oneGib, plan = SyncedPlanTier.Premium),
                    identity = null,
                ),
                onSignUp = {},
                onGetMoreStorage = {},
                onDisconnect = {},
            )
        }

        composeTestRule.onNodeWithText("Plan: Premium").assertIsDisplayed()
    }

    @Test
    fun signedInBeforeTheEntitlementSyncs_saysSettingUpRatherThanShowingZero() {
        // The seconds after signup or a purchase. A "0 B of 0 B used" gauge here would read as
        // "you have no storage" at precisely the wrong moment.
        composeTestRule.setContent {
            ServicesScreenContent(
                cardState = ServicesCardState(storage = null, identity = email()),
                onSignUp = {},
                onGetMoreStorage = {},
                onDisconnect = {},
            )
        }

        // ⚠ Copy CHANGED (`entitlement-trust-anchor-distribution.md` P1c). This state is not only
        // reached during setup — an unverifiable entitlement or an unreachable relay lands here too
        // — so it must not promise progress. It also must not render a 0-byte gauge, which reads as
        // "you have no storage"; both halves are asserted.
        composeTestRule.onNodeWithText("storage details aren", substring = true, ignoreCase = true)
            .assertIsDisplayed()
        composeTestRule.onNodeWithText("Settings → Errors", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithText("Setting up your storage", substring = true).assertDoesNotExist()
        composeTestRule.onNodeWithText("Verified with test@example.com").assertIsDisplayed()
        composeTestRule.onNodeWithText("Sign in or create an account").assertDoesNotExist()
        // Still actionable: the account exists even though its entitlement has not landed.
        composeTestRule.onNodeWithText("Get more storage").assertIsDisplayed()
    }

    @Test
    fun signedIn_managementCtasFireCallbacks() {
        var storageClicks = 0
        var disconnectClicks = 0
        composeTestRule.setContent {
            ServicesScreenContent(
                cardState = ServicesCardState(storage = storage(), identity = email("a@b.c")),
                onSignUp = {},
                onGetMoreStorage = { storageClicks += 1 },
                onDisconnect = { disconnectClicks += 1 },
            )
        }

        composeTestRule.onNodeWithText("Get more storage").performClick()
        composeTestRule.onNodeWithText("Disconnect").performClick()
        assertTrue(storageClicks == 1 && disconnectClicks == 1)
    }

    @Test
    fun manageSubscription_shownAndFires_andNoticeRenders_whenProvided() {
        var manageClicks = 0
        composeTestRule.setContent {
            ServicesScreenContent(
                cardState = ServicesCardState(storage = storage(), identity = email("a@b.c")),
                onSignUp = {},
                onGetMoreStorage = {},
                onDisconnect = {},
                onManageSubscription = { manageClicks += 1 },
                portalNotice = "No paid subscription to manage yet.",
            )
        }

        composeTestRule.onNodeWithText("No paid subscription to manage yet.").assertIsDisplayed()
        composeTestRule.onNodeWithText("Manage subscription").performClick()
        assertEquals(1, manageClicks)
    }

    @Test
    fun manageSubscription_hidden_whenNotProvided() {
        composeTestRule.setContent {
            ServicesScreenContent(
                cardState = ServicesCardState(storage = storage(), identity = email("a@b.c")),
                onSignUp = {},
                onGetMoreStorage = {},
                onDisconnect = {},
            )
        }

        composeTestRule.onNodeWithText("Manage subscription").assertDoesNotExist()
    }

    @Test
    fun deleteAccount_isOfferedToAnEmailSignedInDevice() {
        var deletes = 0
        composeTestRule.setContent {
            ServicesScreenContent(
                cardState = ServicesCardState(storage = storage(), identity = email()),
                onSignUp = {},
                onGetMoreStorage = {},
                onDisconnect = {},
                onDeleteAccount = { deletes += 1 },
            )
        }

        composeTestRule.onNodeWithText("Delete account").performClick()
        assertEquals(1, deletes)
    }

    @Test
    fun deleteAccount_isNotOfferedWithoutAnEmailAccount() {
        // A redeemed code has no account to delete, and a synced-only device has no session.
        composeTestRule.setContent {
            ServicesScreenContent(
                cardState = ServicesCardState(
                    storage = storage(),
                    identity = PublisherAccount.IdentityMethod.ReiKey(source = "code"),
                ),
                onSignUp = {},
                onGetMoreStorage = {},
                onDisconnect = {},
                onDeleteAccount = {},
            )
        }

        composeTestRule.onNodeWithText("Delete account").assertDoesNotExist()
    }

    @Test
    fun aDeviceWhoseSignInEnded_isNotToldItNeverSignedIn() {
        composeTestRule.setContent {
            ServicesScreenContent(
                cardState = ServicesCardState(storage = storage(), identity = null, signInEnded = true),
                onSignUp = {},
                onGetMoreStorage = {},
                onDisconnect = {},
            )
        }

        composeTestRule.onNodeWithText("Your sign-in on this device has ended", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithText("You haven't signed in", substring = true).assertDoesNotExist()
    }

    private companion object {
        /** 2027-01-17 12:00 UTC: the same calendar day in every zone a test machine is likely in. */
        const val JAN_17_2027 = 1_800_187_200_000L
        const val HOUR = 60 * 60 * 1_000L
        const val PLAN = CommerceProducts.BASIC
    }
}
