package org.tenshu.sync.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.identity.EntitlementSignature
import org.tenshu.identity.OwnedRealmMaster
import org.tenshu.identity.RealmStop
import org.tenshu.identity.common.identityServiceCommonModule
import org.tenshu.sync.common.RealmDeletion
import org.tenshu.sync.common.syncServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What the owner's [RealmStop] row guards on its own (`shared-realm-lifecycle.md` §6.2, §8.2). */
class RealmStopRowsTest {

    private val proxy = TestProxy(
        schemaRegistry = createSyntheticTestRegistry().apply {
            registerConfig(syncServiceCommonModule)
            registerConfig(identityServiceCommonModule)
        },
    )
    private val realm = "realm-1"

    private fun stop(deletedAt: Long, state: String) =
        RealmStop.create(proxy.tContext, realm, deletedAt, ByteArray(64), deletedAt + 1_000L, state)

    /** ⚠⚠ A device that has not seen a later step of a stop cannot move it back, and an old stop cannot replace a newer. */
    @Test
    fun theMergerKeepsTheLaterStep_andTheNewerStop() {
        val merger = RealmStopMerger()
        val holding = stop(100L, RealmStop.State.HOLDING)
        val cancelled = stop(100L, RealmStop.State.CANCELLED)
        val erased = stop(100L, RealmStop.State.ERASED)
        val newer = stop(200L, RealmStop.State.HOLDING)

        assertEquals(cancelled, merger.merge(proxy.executionContext, existing = cancelled, incoming = holding))
        assertEquals(cancelled, merger.merge(proxy.executionContext, existing = holding, incoming = cancelled))
        assertEquals(erased, merger.merge(proxy.executionContext, existing = erased, incoming = cancelled))
        assertEquals(newer, merger.merge(proxy.executionContext, existing = cancelled, incoming = newer))
        assertEquals(newer, merger.merge(proxy.executionContext, existing = newer, incoming = cancelled))
    }

    @Test
    fun everyStateButCancelled_keepsTheRealmDown() {
        listOf(
            RealmStop.State.HOLDING, RealmStop.State.CANCELLING, RealmStop.State.RESTORING,
            RealmStop.State.ERASED, RealmStop.State.RELEASED, "a state from a later version",
        ).forEach { assertTrue(RealmStop.State.isInert(it), it) }
        assertEquals(false, RealmStop.State.isInert(RealmStop.State.CANCELLED))
    }

    /** ⚠⚠ Through the hold a stopped realm renews no allowance: that would reserve storage for a realm about to go. */
    @Test
    fun aStoppedRealm_renewsNoAllowance() = runTest {
        var asked = 0
        val issuer = RealmEntitlementIssuer { realmId, _, bytes ->
            asked++
            EntitlementSignature.SignedEntitlement(realmId, "p", org.tenshu.core.common.entitlement.StorageTiers.sharedRealmAllowance(bytes), 0L, Long.MAX_VALUE, ByteArray(64))
        }
        val entitlements = SharedRealmEntitlements(issuer, nowMs = { 1_000L })
        entitlements.bind(proxy.executionContext)
        val master = SyncCryptoManager.KeyPair(ByteArray(32) { 1 }, ByteArray(32) { 2 })
        proxy.executionContext.saveData(OwnedRealmMaster.create(proxy.tContext, realm, master.publicKey, master.privateKey))
        proxy.executionContext.saveData(stop(100L, RealmStop.State.HOLDING))

        assertEquals(false, entitlements.growAfterStorageRejection(realm, observedBytes = 0L))
        assertEquals(0, asked, "commerce was never asked")

        proxy.executionContext.saveData(stop(100L, RealmStop.State.CANCELLED))
        assertTrue(entitlements.growAfterStorageRejection(realm, observedBytes = 0L), "a cancelled stop renews again")
        assertTrue(asked > 0)
    }

    @Test
    fun aReleaseNamingAnotherRealm_isNotSent() = runTest {
        var sent = 0
        val issuer = object : RealmEntitlementIssuer {
            override suspend fun issue(realmId: String, master: SyncCryptoManager.KeyPair, requestedBytes: Long) = null
            override suspend fun release(deletion: RealmDeletion, masterPublicKey: ByteArray): SharedRealmEntitlements.Release {
                sent++
                return SharedRealmEntitlements.Release.RELEASED
            }
        }
        val entitlements = SharedRealmEntitlements(issuer, nowMs = { 1_000L })
        assertEquals(
            SharedRealmEntitlements.Release.FAILED,
            entitlements.release(realm, RealmDeletion("realm-2", 1L, ByteArray(64)), ByteArray(32)),
        )
        assertEquals(0, sent)
    }
}
