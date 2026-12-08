package org.tenshu.sync.proxy

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** When a refused acceptance drop says the member needs an account (`drive-shared-placements.md` §17.5 (1)). */
class AcceptanceNeedsAccountTest {

    private val unauthorized = RuntimeException("Grant drop failed: $UNAUTHORIZED_REJECTION_MARKER: 401")
    private val paymentRequired = RuntimeException("$ENTITLEMENT_REJECTION_MARKER: grant drop refused (402)")
    private val offline = RuntimeException("Grant drop failed: connection refused")

    @Test
    fun a401ToADeviceNeverOnTheRelay_needsAnAccount() {
        assertTrue(acceptanceNeedsAccount(wasMarked = false, unauthorized, personalRealmOnRelay = false))
    }

    /** ⚠⚠ Never a `401` alone: a relay that lost a registered device answers the same. */
    @Test
    fun a401ToADeviceOnTheRelay_doesNot() {
        assertFalse(acceptanceNeedsAccount(wasMarked = false, unauthorized, personalRealmOnRelay = true))
    }

    @Test
    fun a402_needsAnAccountWhereverThePersonalRealmIs() {
        assertTrue(acceptanceNeedsAccount(wasMarked = false, paymentRequired, personalRealmOnRelay = true))
    }

    @Test
    fun aNetworkError_keepsTheMarkAsItWas() {
        assertFalse(acceptanceNeedsAccount(wasMarked = false, offline, personalRealmOnRelay = false))
        assertTrue(acceptanceNeedsAccount(wasMarked = true, offline, personalRealmOnRelay = true))
    }
}
