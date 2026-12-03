package org.tenshu.sync.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.entitlement.StorageTiers
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.identity.EntitlementSignature
import org.tenshu.identity.OwnedRealmMaster
import org.tenshu.identity.common.identityServiceCommonModule
import org.tenshu.sync.common.RealmContext
import org.tenshu.sync.common.syncServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * ⚠⚠ SL-8's D15: an owner who deleted their account and signed in again on the same device holds a share record still
 * within its half-life, so nothing renewed it for days, and commerce kept the share due for erasure (members kept the
 * "will stop being available" notice). Only a granted reservation clears the due row, so a new commerce session renews
 * every owned share once.
 */
class RealmAllowanceSessionTest {

    private val proxy = TestProxy(
        schemaRegistry = createSyntheticTestRegistry().apply {
            registerConfig(syncServiceCommonModule)
            registerConfig(identityServiceCommonModule)
        },
    )
    private val realm = "realm-1"

    private class Issuer(var session: String?) : RealmEntitlementIssuer {
        var asked = 0
        override suspend fun issue(realmId: String, master: SyncCryptoManager.KeyPair, requestedBytes: Long) =
            EntitlementSignature.SignedEntitlement(
                realmId, "p", StorageTiers.sharedRealmAllowance(requestedBytes), 0L, 10_000_000L, ByteArray(64),
            ).also { asked++ }

        override fun sessionMarker(): String? = session
    }

    private fun realmContext() = RealmContext(
        ownerId = realm,
        deviceId = "d",
        derivedKeys = SyncCryptoManager.DerivedKeys(ByteArray(32) { 1 }, ByteArray(32) { 2 }),
        deviceSigningKeyPair = SyncCryptoManager.KeyPair(ByteArray(32) { 3 }, ByteArray(32) { 3 }),
        masterKeyPair = null,
    )

    @Test
    fun aNewSession_renewsAnOwnedShare_withinItsHalfLife_once() = runTest {
        val issuer = Issuer(session = "session-a")
        var now = 1_000L
        val entitlements = SharedRealmEntitlements(issuer, nowMs = { now })
        entitlements.bind(proxy.executionContext)
        proxy.executionContext.saveData(OwnedRealmMaster.create(proxy.tContext, realm, ByteArray(32) { 1 }, ByteArray(32) { 2 }))

        entitlements.renewDue(listOf(realmContext()))
        assertEquals(1, issuer.asked, "no record yet")
        entitlements.renewDue(listOf(realmContext()))
        assertEquals(1, issuer.asked, "the record is fresh and was renewed under this session")

        issuer.session = "session-b" // the account deleted, and signed in again on this device
        entitlements.renewDue(listOf(realmContext()))
        assertEquals(1, issuer.asked, "a record renewed within the hour is not renewed again for a session alone")
        now += SharedRealmEntitlements.SESSION_RENEW_MIN_AGE_MS
        entitlements.renewDue(listOf(realmContext()))
        assertEquals(2, issuer.asked, "⚠⚠ renewed under the new session, days before its half-life")
        entitlements.renewDue(listOf(realmContext()))
        assertEquals(2, issuer.asked, "once")

        issuer.session = null // signed out: nothing to renew under
        entitlements.renewDue(listOf(realmContext()))
        assertEquals(2, issuer.asked)
    }
}
