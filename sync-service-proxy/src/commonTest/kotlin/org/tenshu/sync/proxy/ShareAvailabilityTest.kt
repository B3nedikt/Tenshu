package org.tenshu.sync.proxy

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.proxy.InMemoryFileDatabase
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.relation.installRelationMaintainer
import org.tenshu.core.common.security.AccountClosureClaims
import org.tenshu.core.common.security.AccountClosureScope
import org.tenshu.core.common.security.encodeAccountClosureToken
import org.tenshu.core.common.security.ownerIdForMasterPublicKey
import org.tenshu.core.common.util.toByteArray
import org.tenshu.core.entity.DataId
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.core.toTString
import org.tenshu.identity.EndedShare
import org.tenshu.identity.MemberAuthorityKey
import org.tenshu.identity.OwnedRealmMaster
import org.tenshu.identity.SharedRealmMembership
import org.tenshu.identity.common.identityServiceCommonModule
import org.tenshu.sync.RemoveUnavailableShare
import org.tenshu.sync.ShareAvailability
import org.tenshu.sync.common.MemberStanding
import org.tenshu.sync.common.SyncRelay
import org.tenshu.sync.common.syncServiceCommonModule
import org.tenshu.sync.proxy.impl.GetShareAvailabilityImplementation
import org.tenshu.sync.proxy.impl.RemoveUnavailableShareImplementation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * SL-7 on a member's device (`shared-realm-lifecycle.md` §7.2): an end date needs a closure record the A29 issuer
 * signed; the relay's unsigned "erased" only lets the user remove the copy, and nothing is ever removed without that.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ShareAvailabilityTest {

    private class StandingRelay(inner: SyncRelay) : SyncRelay by inner {
        var answer: (String) -> MemberStanding? = { MemberStanding(null, null, erased = false) }
        val asked = mutableListOf<String>()

        override suspend fun realmStanding(
            realmId: String,
            memberAuthorityPublicKey: ByteArray?,
            masterPublicKey: ByteArray?,
        ): MemberStanding? {
            asked += realmId
            return answer(realmId)
        }

        override suspend fun memberStanding(realmId: String, memberAuthorityPublicKey: ByteArray): MemberStanding? =
            realmStanding(realmId, memberAuthorityPublicKey, null)
    }

    private class Fixture(scope: CoroutineScope, fakeMemberRealms: Boolean = false) {
        val proxy = TestProxy(schemaRegistry = createSyntheticTestRegistry(), coroutineScope = scope).apply {
            schemaRegistry.registerConfig(syncServiceCommonModule)
            schemaRegistry.registerConfig(identityServiceCommonModule)
            executionContext.installRelationMaintainer()
        }
        val context get() = proxy.executionContext
        val crypto: SyncCryptoManager = proxy.tContext.syncCryptoManager()
        val manager = SyncManagerImpl(crypto, InMemorySecureStorageDelegate(), proxy.tContext).apply {
            initialize("personal phrase placeholder words go here now")
        }
        val registry = RealmRegistry(manager)
        val master = crypto.generateDeviceSigningKeyPair()
        val realmId = ownerIdForMasterPublicKey(master.publicKey)
        val issuer = crypto.generateDeviceSigningKeyPair()
        val relay = StandingRelay(MockSyncRelay(proxy.tContext, simulateLatency = false))
        var now = 1_000_000_000L
        val ender = SharedRealmEnder(context, manager, crypto, registry, relay, InMemoryFileDatabase(), scope, { now })
            .also { registry.sharedRealmEnder = it }
        val tracker = ShareAvailabilityTracker(
            relay = relay,
            trustedIssuerKeys = { listOf(issuer.publicKey) },
            verify = crypto::verifyEd25519,
            memberRealms = {
                if (fakeMemberRealms) listOf(ShareAvailabilityTracker.MemberRealm(realmId, ByteArray(32), null))
                else ender.memberRealms()
            },
            scope = scope,
            nowMs = { now },
        ).also { registry.shareAvailability = it }

        fun holdAsMember(
            realm: String = realmId,
            role: String = SharedRealmMembership.Role.MEMBER,
            issuedAt: Long = 0L,
        ): ByteArray {
            val key = crypto.generateDeviceSigningKeyPair().publicKey
            context.saveData(
                MemberAuthorityKey.create(
                    proxy.tContext, realm, key, ByteArray(32) { 9 },
                    ByteArray(8) + issuedAt.toByteArray() + ByteArray(64),
                ),
                origin = WriteOrigin.SYNC_INGEST,
            )
            context.saveData(
                SharedRealmMembership.create(proxy.tContext, realm, byteArrayOf(1, 2, 3), role),
                origin = WriteOrigin.SYNC_INGEST,
            )
            return key
        }

        fun closureRecord(signer: SyncCryptoManager.KeyPair = issuer, realm: String = realmId) = encodeAccountClosureToken(
            AccountClosureClaims(
                ownerId = realm, closedAtSec = now / 1_000 - 10, issuedAtSec = now / 1_000 - 5,
                expiresAtSec = now / 1_000 + 3_600, scope = AccountClosureScope.SHARED_REALM_NOTICE,
            ),
        ) { crypto.signEd25519(signer.privateKey, it) }

        fun closing(token: String) = MemberStanding(null, null, erased = false, accountClosure = token, closureErasesAt = now + 1_000)
        fun erased() = MemberStanding(master.publicKey, null, erased = false, realmErased = true)

        fun membership(realm: String = realmId): Data? = context.database.getData(
            DataId.StringDataId.create(proxy.tContext, SharedRealmMembership.ID, realm),
        )

        fun memberKey(realm: String = realmId): Data? = context.database.getData(
            DataId.StringDataId.create(proxy.tContext, MemberAuthorityKey.ID, realm),
        )

        fun journal(realm: String = realmId): EndedShare? = context.database.getData(
            DataId.StringDataId.create(proxy.tContext, EndedShare.ID, realm),
        ) as? EndedShare

        suspend fun remove(realm: String = realmId) = RemoveUnavailableShareImplementation(registry).execute<Data?>(
            executionContext = context,
            operationContext = null,
            implementationFactory = { null },
            caller = null,
            params = mapOf(RemoveUnavailableShare.Params.REALM_ID to realm.toTString(proxy.tContext)),
        )

        suspend fun listed(): List<ShareAvailability> = GetShareAvailabilityImplementation(registry).execute<TList<ShareAvailability>>(
            executionContext = context, operationContext = null, implementationFactory = { null }, caller = null, params = null,
        ).toList()
    }

    @Test
    fun aClosureTheIssuerSigned_showsTheEndDate() = runTest {
        val f = Fixture(backgroundScope)
        f.holdAsMember()
        f.tracker.observe(f.realmId, f.closing(f.closureRecord()))
        assertEquals(
            ShareAvailabilityTracker.State(erasesAt = f.now + 1_000, unavailable = false, closureExpiresAt = f.now + 3_600_000),
            f.tracker.current()[f.realmId],
        )
        val listed = f.listed().single()
        assertEquals(f.now + 1_000, listed.erasesAt.toEpochMilliseconds())
        assertFalse(listed.unavailable.get())
    }

    /** ⚠⚠ A relay can withhold a record, never invent one: a forged one shows nothing and marks nothing gone. */
    @Test
    fun aForgedClosure_showsNothing() = runTest {
        val f = Fixture(backgroundScope)
        f.holdAsMember()
        f.tracker.observe(f.realmId, f.closing(f.closureRecord(signer = f.crypto.generateDeviceSigningKeyPair())))
        assertNull(f.tracker.current()[f.realmId])
        assertFalse(f.tracker.isUnavailable(f.realmId))
        assertTrue(f.listed().isEmpty())
    }

    @Test
    fun aClosureForAnotherRealm_showsNothing() = runTest {
        val f = Fixture(backgroundScope)
        f.holdAsMember()
        f.tracker.observe(f.realmId, f.closing(f.closureRecord(realm = "another-realm")))
        assertNull(f.tracker.current()[f.realmId])
    }

    /** ⚠⚠ R6: the relay's unsigned word offers the removal, and removes nothing, on any path. */
    @Test
    fun theRelaySayingErased_deletesNothing_evenAfterA401() = runTest {
        val f = Fixture(backgroundScope)
        f.holdAsMember()
        f.relay.answer = { f.erased() }

        f.ender.onRefused(f.realmId)
        runCurrent()
        f.ender.resumeUnfinished()
        runCurrent()

        assertTrue(f.tracker.isUnavailable(f.realmId), "the 401's answer was heard")
        assertNotNull(f.membership(), "the membership stays")
        assertNotNull(f.memberKey(), "the member key stays")
        assertNull(f.journal(), "no cleanup was started")
        assertTrue(f.listed().single().unavailable.get())
    }

    @Test
    fun aLaterAnswerWithoutTheRecord_clearsTheEndDate() = runTest {
        val f = Fixture(backgroundScope)
        f.holdAsMember()
        f.tracker.observe(f.realmId, f.closing(f.closureRecord()))
        f.tracker.observe(f.realmId, MemberStanding(null, null, erased = false))
        assertNull(f.tracker.current()[f.realmId], "a reopened account's record lapses, and so does the notice")
    }

    /** A relay that did not answer is asked again on the next cycle, not a day later (Codex). */
    @Test
    fun anUnansweredCheck_isRetriedSoon_notADayLater() = runTest {
        val f = Fixture(backgroundScope)
        f.holdAsMember()
        f.relay.answer = { null }

        f.tracker.onSyncCycle()
        runCurrent()
        f.relay.answer = { f.erased() }
        f.now += ShareAvailabilityTracker.UNANSWERED_RETRY_MS
        f.tracker.onSyncCycle()
        runCurrent()

        assertEquals(listOf(f.realmId, f.realmId), f.relay.asked)
        assertTrue(f.tracker.isUnavailable(f.realmId))
    }

    @Test
    fun theDailyCheck_asksAboutMemberRealms_onceADay_andNeverAboutAnOwnedOne() = runTest {
        val f = Fixture(backgroundScope)
        f.holdAsMember()
        f.holdAsMember(realm = "owned-realm", role = SharedRealmMembership.Role.OWNER)

        f.tracker.onSyncCycle()
        runCurrent()
        assertEquals(listOf(f.realmId), f.relay.asked)

        f.tracker.onSyncCycle()
        runCurrent()
        assertEquals(listOf(f.realmId), f.relay.asked, "not again within the day")

        f.now += ShareAvailabilityTracker.CHECK_INTERVAL_MS
        f.tracker.onSyncCycle()
        runCurrent()
        assertEquals(listOf(f.realmId, f.realmId), f.relay.asked)
    }

    @Test
    fun removingAFolderThatIsStillAvailable_isRefused_andDeletesNothing() = runTest {
        val f = Fixture(backgroundScope)
        f.holdAsMember()
        f.tracker.observe(f.realmId, f.closing(f.closureRecord()))

        assertFailsWith<SharedRealmGrantException> { f.remove() }
        assertNotNull(f.membership())
        assertNull(f.journal())
    }

    /** ⚠ Defence in depth: even a tracker that wrongly lists an owned realm cannot get it removed. */
    @Test
    fun anOwnedFolder_isNeverRemovedThisWay() = runTest {
        val f = Fixture(backgroundScope, fakeMemberRealms = true)
        f.holdAsMember(role = SharedRealmMembership.Role.OWNER)
        f.context.saveData(OwnedRealmMaster.create(f.proxy.tContext, f.realmId, f.master.publicKey, f.master.privateKey))
        f.tracker.observe(f.realmId, f.erased())
        assertTrue(f.tracker.isUnavailable(f.realmId))

        assertFailsWith<SharedRealmGrantException> { f.remove() }
        assertNotNull(f.membership())
        assertNull(f.journal())
    }

    @Test
    fun removingAnUnavailableFolder_deletesThisCopy_withNoNotice() = runTest {
        val f = Fixture(backgroundScope)
        f.holdAsMember(issuedAt = 777L)
        f.tracker.observe(f.realmId, f.erased())
        f.now = 9_000_000_000L // this device's clock, far ahead of the owner's

        f.remove()

        // ⚠⚠ Finding 10: the leftover guard keeps the grant's own time, which the owner signed, never this clock.
        assertEquals(777L, f.journal()!!.revokedAt.toEpochMilliseconds())

        assertNull(f.membership())
        assertNull(f.memberKey())
        val journal = assertNotNull(f.journal())
        assertEquals(EndedShare.Reason.UNAVAILABLE, journal.reason.get())
        assertTrue(journal.cleanedUp.get())
        assertTrue(journal.dismissed.get(), "the user just did it: no notice")
        assertTrue(f.registry.isEnded(f.realmId), "and the realm stays down")
        assertTrue(f.listed().isEmpty())
    }

    /**
     * ⚠⚠ Finding 10: a closing notice is read against its record's expiry. The record lives two commerce sweeps; a share
     * its owner took back must stop saying it ends once the last one ran out, not a day later at the next check.
     */
    @Test
    fun aClosingNotice_endsWhenItsRecordExpires_andTheCheckComesBackThen() = runTest {
        val f = Fixture(backgroundScope)
        f.holdAsMember()
        f.relay.answer = { f.closing(f.closureRecord()) }
        f.tracker.checkOne(ShareAvailabilityTracker.MemberRealm(f.realmId, ByteArray(32), null))
        assertNotNull(f.tracker.current()[f.realmId]?.erasesAt)

        f.now += 3_600_000L
        assertNull(f.tracker.current()[f.realmId], "its record ran out")

        f.relay.asked.clear()
        f.tracker.onSyncCycle()
        testScheduler.runCurrent()
        assertEquals(listOf(f.realmId), f.relay.asked, "asked again at the record's expiry, not a day later")
    }

    /** ⚠ Finding 10: a check the relay does not answer backs off, rather than asking on every tick. */
    @Test
    fun anUnansweredCheck_backsOff() = runTest {
        val f = Fixture(backgroundScope)
        f.holdAsMember()
        f.relay.answer = { null }
        fun cycle() {
            f.tracker.onSyncCycle()
            testScheduler.runCurrent()
        }

        cycle()
        cycle()
        assertEquals(1, f.relay.asked.size, "not again on the next tick")
        f.now += ShareAvailabilityTracker.UNANSWERED_RETRY_MS
        cycle()
        assertEquals(2, f.relay.asked.size)
        f.now += ShareAvailabilityTracker.UNANSWERED_RETRY_MS
        cycle()
        assertEquals(2, f.relay.asked.size, "the wait doubled")
        f.now += ShareAvailabilityTracker.UNANSWERED_RETRY_MS
        cycle()
        assertEquals(3, f.relay.asked.size)
    }

    /**
     * ⚠⚠ Finding 7: a folder whose access ended here can get its membership row back by sync, without its member key.
     * `GetEndedSharedRealms` names it, so *Shared with me* leaves out a folder this device can no longer open, and stops
     * naming it once a new invitation brought a key of its own.
     */
    @Test
    fun anEndedFolderWhoseMembershipCameBack_isNamedEnded_untilANewKeyArrives() = runTest {
        val f = Fixture(backgroundScope)
        f.holdAsMember()
        f.tracker.observe(f.realmId, f.erased())
        f.remove()
        suspend fun ended() = org.tenshu.sync.proxy.impl.GetEndedSharedRealmsImplementation(f.registry).execute<TList<TString>>(
            executionContext = f.context, operationContext = null, implementationFactory = { null }, caller = null, params = null,
        ).toList().map { it.get() }
        assertEquals(emptyList(), ended(), "no membership row, nothing to leave out")

        f.context.saveData(
            SharedRealmMembership.create(f.proxy.tContext, f.realmId, byteArrayOf(1, 2, 3), SharedRealmMembership.Role.MEMBER),
            origin = WriteOrigin.SYNC_INGEST,
        )
        assertEquals(listOf(f.realmId), ended(), "the row came back without its key")

        f.holdAsMember()
        assertEquals(emptyList(), ended(), "a new invitation's key: live again")
    }
}
