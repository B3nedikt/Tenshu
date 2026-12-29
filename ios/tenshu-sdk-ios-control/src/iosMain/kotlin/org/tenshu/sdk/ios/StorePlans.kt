package org.tenshu.sdk.ios

import app.tenshu.control.data.BillingRail
import app.tenshu.control.data.PublisherClient
import app.tenshu.control.ui.screens.services.StorePlansSnapshot
import app.tenshu.control.ui.screens.services.loadStorePlans
import app.tenshu.control.ui.screens.services.storeVerifyKey

/**
 * The commerce half of buying a plan on iOS (`commerce-store-link-out.md` P5). SwiftUI and StoreKit do the purchase;
 * this says what may be bought and hands the signed transaction to commerce. Obtained via [ControlSurface.storePlans].
 *
 * ⚠⚠ A purchase counts once commerce has verified it, never on StoreKit's word: the plan the app shows is the synced
 * one, which follows the verification.
 */
class StorePlans internal constructor(private val client: PublisherClient) {

    /** What this account may buy from the App Store now. Also brings the plan it holds up to date ([loadStorePlans]). */
    suspend fun load(): StorePlansSnapshot = loadStorePlans(client, BillingRail.APPLE)

    /**
     * Hand StoreKit's signed transaction (`jwsRepresentation`) to commerce; the answer as [storeVerifyKey] gives it.
     * Safe to repeat: commerce books a period once.
     */
    suspend fun verify(signedTransaction: String): String =
        storeVerifyKey(client.verifyStorePurchase(BillingRail.APPLE, signedTransaction))
}
