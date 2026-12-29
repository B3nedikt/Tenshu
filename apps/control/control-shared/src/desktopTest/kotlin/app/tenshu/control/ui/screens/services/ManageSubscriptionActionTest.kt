package app.tenshu.control.ui.screens.services

import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertSame

/** The billing-portal button follows the store-build gate, not only whether a browser exists. */
class ManageSubscriptionActionTest {
    private val openPortal: () -> Unit = {}
    private val openPlay: () -> Unit = {}

    private fun action(allowed: Boolean, browser: Boolean, billedBy: String?) =
        manageSubscriptionAction(allowed, browser, openPortal, billedBy, openPlay)

    @Test
    fun aStripeBilledPlan_getsThePortal_onlyWhereTheBuildMayLinkToIt() {
        assertSame(openPortal, action(allowed = true, browser = true, billedBy = "Stripe"))
        assertNull(action(allowed = false, browser = true, billedBy = "Stripe"))
        assertNull(action(allowed = true, browser = false, billedBy = "Stripe"))
    }

    /** A plan Google bills is managed at Play, also in a Play build, which may not link to the portal. */
    @Test
    fun aGoogleBilledPlan_leadsToPlay_inAnyBuild() {
        for (allowed in listOf(true, false)) assertSame(openPlay, action(allowed, browser = true, billedBy = "Google"))
        assertNull(action(allowed = true, browser = false, billedBy = "Google"))
    }

    /** ⚠ Never the Stripe portal: it has no subscription of Apple's to cancel. */
    @Test
    fun anAppleBilledPlan_hasNoButton() {
        assertNull(action(allowed = true, browser = true, billedBy = "Apple"))
    }

    /** ⚠ Before commerce has said who bills, the portal would be a guess, and wrong for a store plan. */
    @Test
    fun untilItIsKnownWhoBills_thereIsNoButton() {
        assertNull(action(allowed = true, browser = true, billedBy = null))
    }

    /** A lapsed Stripe plan reads Free: the portal is where its card is fixed. */
    @Test
    fun aFreeOrRedeemedPlan_keepsThePortal() {
        for (by in listOf("Free", "Code")) assertSame(openPortal, action(allowed = true, browser = true, billedBy = by))
    }
}
