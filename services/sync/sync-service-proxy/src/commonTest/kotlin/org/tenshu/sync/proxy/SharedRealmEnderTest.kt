package org.tenshu.sync.proxy

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.proxy.DataObserver
import org.tenshu.core.common.proxy.InMemoryFileDatabase
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.relation.installRelationMaintainer
import org.tenshu.core.common.security.ownerIdForMasterPublicKey
import org.tenshu.core.common.util.toByteArray
import org.tenshu.core.entity.DataId
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.identity.EndedShare
import org.tenshu.identity.MemberAuthorityKey
import org.tenshu.identity.SharedRealmMembership
import org.tenshu.identity.common.identityServiceCommonModule
import org.tenshu.sync.common.MemberStanding
import org.tenshu.sync.common.MembershipRevocation
import org.tenshu.sync.common.SyncRelay
import org.tenshu.sync.common.syncServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The decisions that delete a member's copy (`shared-realm-lifecycle.md` §5.1, §5.3), at the orderings a
 * running system only reaches by luck.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SharedRealmEnderTest {

    private class StandingRelay(inner: SyncRelay) : SyncRelay by inner {
        var answer: (ByteArray) -> MemberStanding? = { MemberStanding(null, null, erased = false) }
        var onAsk: () -> Unit = {}
        var asks = 0

        override suspend fun memberStanding(realmId: String, memberAuthorityPublicKey: ByteArray): MemberStanding? {
            asks++
            onAsk()
            return answer(memberAuthorityPublicKey)
        }

        // ⚠ `by inner` forwards this too, past the override above: the ender asks this way since SL-6.
        override suspend fun realmStanding(
            realmId: String,
            memberAuthorityPublicKey: ByteArray?,
            masterPublicKey: ByteArray?,
        ): MemberStanding? = memberAuthorityPublicKey?.let { memberStanding(realmId, it) }
    }

    /** Records when the cleanup waited for the store, and what its journal said at that moment. */
    private class RecordingFiles(
        private val files: InMemoryFileDatabase = InMemoryFileDatabase(),
    ) : org.tenshu.core.common.proxy.FileDatabase by files {
        var onAwait: () -> Unit = {}

        override suspend fun awaitWrites() = onAwait()
    }

    private class Fixture(scope: CoroutineScope) {
        val proxy = TestProxy(schemaRegistry = createSyntheticTestRegistry(), coroutineScope = scope).apply {
            schemaRegistry.registerConfig(syncServiceCommonModule)
            schemaRegistry.registerConfig(identityServiceCommonModule)
            sessionContext.installRelationMaintainer()
        }
        val context get() = proxy.sessionContext
        val crypto: SyncCryptoManager = proxy.tContext.syncCryptoManager()
        val manager = SyncManagerImpl(crypto, InMemorySecureStorageDelegate(), proxy.tContext).apply {
            initialize("personal phrase placeholder words go here now")
            // A device with an account, whose personal realm the relay knows: the ordinary case.
            realmRelayRegistered = true
        }
        val registry = RealmRegistry(manager)
        val master = crypto.generateDeviceSigningKeyPair()
        val realmId = ownerIdForMasterPublicKey(master.publicKey)
        val relay = StandingRelay(MockSyncRelay(proxy.tContext, simulateLatency = false))
        var now = 1_000_000L
        val files = RecordingFiles()
        val ender = SharedRealmEnder(
            context, manager, crypto, registry, relay, files, scope, { now },
        ).also { registry.sharedRealmEnder = it }
        val deletions = mutableListOf<Pair<String, WriteOrigin>>()

        init {
            context.proxy.observerRegistry.add(SharedRealmEndObserver(context, registry))
            context.proxy.observerRegistry.add(object : DataObserver {
                override fun onDataSaved(data: Data, origin: WriteOrigin) = Unit
                override fun onDataDeleted(dataId: DataId, origin: WriteOrigin) {
                    (dataId as? DataId.StringDataId)?.let { deletions += it.type.get() to origin }
                }
            })
        }

        fun holdKey(
            key: ByteArray = crypto.generateDeviceSigningKeyPair().publicKey,
            origin: WriteOrigin = WriteOrigin.SYNC_INGEST,
            issuedAt: Long = 0L,
        ): ByteArray {
            context.saveData(
                MemberAuthorityKey.create(
                    proxy.tContext, realmId, key, ByteArray(32) { 9 },
                    ByteArray(8) + issuedAt.toByteArray() + ByteArray(64),
                ),
                origin = origin,
            )
            context.saveData(
                SharedRealmMembership.create(
                    proxy.tContext, realmId, byteArrayOf(1, 2, 3), SharedRealmMembership.Role.MEMBER,
                ),
                origin = origin,
            )
            return key
        }

        fun revoked(key: ByteArray) = MemberStanding(
            master.publicKey,
            MembershipRevocation(
                realmId, key, 1L, 5L,
                crypto.signEd25519(master.privateKey, MembershipRevocation.message(realmId, key, 1L, 5L)),
            ),
            erased = false,
        )

        fun stopped(at: Long) = MemberStanding(
            master.publicKey, null, erased = false,
            realmDeletion = org.tenshu.sync.common.RealmDeletion(
                realmId, at, crypto.signEd25519(master.privateKey, org.tenshu.sync.common.RealmDeletion.message(realmId, at)),
            ),
            erasesAt = at + 7L * 24 * 60 * 60 * 1000,
        )

        fun completePull() {
            val pull = registry.personalPulls.begin()
            registry.personalPulls.finish(pull, complete = true)
        }

        fun stored(): ByteArray? = (context.database.getData(
            DataId.StringDataId.create(proxy.tContext, MemberAuthorityKey.ID, realmId),
        ) as? MemberAuthorityKey)?.publicKey?.get()

        fun membership(): Data? = context.database.getData(
            DataId.StringDataId.create(proxy.tContext, SharedRealmMembership.ID, realmId),
        )

        fun journal(): EndedShare? = context.database.getData(
            DataId.StringDataId.create(proxy.tContext, EndedShare.ID, realmId),
        ) as? EndedShare

        fun writeJournal(key: ByteArray, learnedFromRecord: Boolean = true) {
            context.saveData(
                EndedShare.create(
                    proxy.tContext, realmId, "Trip", EndedShare.Reason.REMOVED, 1L, key, 5L, learnedFromRecord, false,
                ),
            )
        }
    }

    /** ⚠⚠ iOS route 1: another process ends the realm in the shared store; a download here sees it at once. */
    @Test
    fun aDownloadSeesAnEndRecordedByAnotherProcess() = runTest {
        val f = Fixture(backgroundScope)
        val key = f.holdKey()
        val watch = f.registry.endWatch(f.realmId)
        assertFalse(watch())

        f.writeJournal(key)

        assertTrue(watch(), "this process's count has not moved, but the store says ended")
    }

    @Test
    fun aGenuineRecordWaitsForAPersonalPullThatBeganAfterIt() = runTest {
        val f = Fixture(backgroundScope)
        val key = f.holdKey()
        f.relay.answer = { f.revoked(it) }

        assertEquals(MemberRecordStanding.UNDECIDED, f.ender.assess(f.realmId).standing, "seen, not yet confirmed")
        assertEquals(MemberRecordStanding.UNDECIDED, f.ender.assess(f.realmId).standing, "still no pull")

        f.completePull()

        assertEquals(MemberRecordStanding.REVOKED, f.ender.assess(f.realmId).standing)
        assertEquals(key.toList(), f.stored()?.toList(), "asking deletes nothing")
    }

    @Test
    fun aPullAlreadyRunningWhenTheRecordWasSeen_doesNotCount() = runTest {
        val f = Fixture(backgroundScope)
        f.holdKey()
        f.relay.answer = { f.revoked(it) }
        val running = f.registry.personalPulls.begin()

        assertEquals(MemberRecordStanding.UNDECIDED, f.ender.assess(f.realmId).standing)
        f.registry.personalPulls.finish(running, complete = true)

        assertEquals(MemberRecordStanding.UNDECIDED, f.ender.assess(f.realmId).standing)
    }

    /** ⚠⚠ The pull landed a new invitation's key while the question about the old one was on the wire. */
    @Test
    fun aNewKeyLandingDuringTheQuestion_cancelsTheEnd() = runTest {
        val f = Fixture(backgroundScope)
        val old = f.holdKey()
        f.relay.answer = { f.revoked(old) }
        f.ender.assess(f.realmId).standing
        f.completePull()
        f.relay.onAsk = {
            f.holdKey()
            f.relay.onAsk = {}
        }

        assertEquals(MemberRecordStanding.NOT_REVOKED, f.ender.assess(f.realmId).standing)
    }

    /** ⚠⚠ The end waited for the grant lock while a new invitation was accepted. That one was never judged. */
    @Test
    fun aKeyAcceptedWhileTheEndWaitsForTheLock_endsNothing() = runTest {
        val f = Fixture(backgroundScope)
        f.holdKey()
        f.relay.answer = { f.revoked(it) }
        f.ender.assess(f.realmId)
        f.completePull()
        f.registry.grantOps.lock()

        f.ender.onRefused(f.realmId)
        runCurrent()
        val invitation = f.holdKey()
        f.registry.grantOps.unlock()
        runCurrent()

        assertEquals(invitation.toList(), f.stored()?.toList(), "the new invitation's key stays")
        assertNotNull(f.membership())
        assertNull(f.journal(), "and nothing ended")
    }

    /** ⚠⚠ A new invitation's key landed by ingest while the realm's rows were being walked. */
    @Test
    fun aKeyArrivingDuringTheCleanup_keepsThePersonalRows() = runTest {
        val f = Fixture(backgroundScope)
        val old = f.holdKey()
        var invitation: ByteArray? = null
        f.registry.cleanupCheckpoint = { step ->
            if (step == SharedRealmCleanupStep.BYTES_DELETED && invitation == null) invitation = f.holdKey()
        }

        f.ender.endRevoked(f.realmId, old, revokedAt = 5L)

        assertEquals(invitation!!.toList(), f.stored()?.toList())
        assertNotNull(f.membership(), "the new membership was not deleted")
        assertTrue(f.journal()!!.dismissed.get(), "and the old access's notice is retired")
        assertTrue(f.deletions.none { it.first == SharedRealmMembership.ID }, "nothing was tombstoned")
    }

    /** ⚠⚠ A re-invitation lands right after the personal deletes. The "done" record must not mark it ended. */
    @Test
    fun aRejoinRightAfterTheDeletes_isNotMarkedEnded() = runTest {
        val f = Fixture(backgroundScope)
        val old = f.holdKey()
        f.registry.cleanupCheckpoint = { step ->
            if (step == SharedRealmCleanupStep.PERSONAL_ROWS_DELETED) {
                f.holdKey()
                f.ender.onRejoined(f.realmId)
            }
        }

        f.ender.endRevoked(f.realmId, old, revokedAt = 5L)

        assertTrue(f.journal()!!.dismissed.get(), "the restored share is not listed as ended")
        assertFalse(f.ender.isEnded(f.realmId))
    }

    /** ⚠⚠ Accepting a new invitation retires the old notice but keeps the guard against pre-removal grants. */
    @Test
    fun aRejoinKeepsTheLeftoverGuard() = runTest {
        val f = Fixture(backgroundScope)
        val old = f.holdKey()
        f.ender.endRevoked(f.realmId, old, revokedAt = 5L)
        f.holdKey()

        f.ender.onRejoined(f.realmId)

        assertTrue(f.journal()!!.dismissed.get(), "no notice")
        assertFalse(f.ender.isEnded(f.realmId))
        assertEquals(LeftoverGrant.YES, f.ender.leftoverGrant(f.realmId, issuedAt = 4L), "and the guard stands")
    }

    /** Removed, invited again, then removed again: the second end is followed too, past the old journal. */
    @Test
    fun aFollowerFollowsASecondRemoval() = runTest {
        val f = Fixture(backgroundScope)
        val first = f.holdKey()
        f.ender.endRevoked(f.realmId, first, revokedAt = 5L)
        val second = f.holdKey()
        f.ender.onRejoined(f.realmId)

        f.context.deleteData(
            DataId.StringDataId.create(f.proxy.tContext, SharedRealmMembership.ID, f.realmId),
            WriteOrigin.SYNC_INGEST,
        )

        val journal = assertNotNull(f.journal())
        assertEquals(second.toList(), journal.endedAuthority.get().toList(), "a journal for the second end")
        assertFalse(journal.dismissed.get(), "with a notice of its own")
        assertTrue(f.ender.isEnded(f.realmId))
    }

    /** ⚠⚠ The browser's store deletes in the background, so "done" waits for it. */
    @Test
    fun theCleanupIsRecordedDoneOnlyAfterTheStoreHasDeleted() = runTest {
        val f = Fixture(backgroundScope)
        val key = f.holdKey()
        var doneWhenAwaited: Boolean? = null
        f.files.onAwait = { doneWhenAwaited = f.journal()?.cleanedUp?.get() }

        f.ender.endRevoked(f.realmId, key, revokedAt = 5L)

        assertEquals(false, doneWhenAwaited, "the store was waited for before the journal said done")
        assertTrue(f.journal()!!.cleanedUp.get())
    }

    /** ⚠⚠ A device that followed tombstones has no revocation time of its own, and must not accept a leftover. */
    @Test
    fun aFollowingDevice_learnsWhenTheOwnerRevoked_beforeJudgingAGrant() = runTest {
        val f = Fixture(backgroundScope)
        val key = f.holdKey()
        f.context.saveData(
            EndedShare.create(f.proxy.tContext, f.realmId, "Trip", EndedShare.Reason.REMOVED, 1L, key, 0L, false, true),
        )
        f.relay.answer = { null }

        assertEquals(LeftoverGrant.UNKNOWN, f.ender.leftoverGrant(f.realmId, issuedAt = 4L), "no answer, no verdict")

        f.relay.answer = { f.revoked(it) }
        assertEquals(LeftoverGrant.YES, f.ender.leftoverGrant(f.realmId, issuedAt = 4L), "signed before the revocation")
        assertEquals(LeftoverGrant.NO, f.ender.leftoverGrant(f.realmId, issuedAt = 6L), "signed after it")
        assertEquals(5L, f.journal()!!.revokedAt.toEpochMilliseconds(), "kept, so it is asked once")

        val asked = f.relay.asks
        f.ender.leftoverGrant(f.realmId, issuedAt = 4L)
        assertEquals(asked, f.relay.asks)
    }

    @Test
    fun aForgedRecordGivesAFollowerNoTime() = runTest {
        val f = Fixture(backgroundScope)
        val key = f.holdKey()
        f.context.saveData(
            EndedShare.create(f.proxy.tContext, f.realmId, "Trip", EndedShare.Reason.REMOVED, 1L, key, 0L, false, true),
        )
        val attacker = f.crypto.generateDeviceSigningKeyPair()
        f.relay.answer = {
            MemberStanding(
                f.master.publicKey,
                MembershipRevocation(
                    f.realmId, key, 1L, 5L,
                    f.crypto.signEd25519(attacker.privateKey, MembershipRevocation.message(f.realmId, key, 1L, 5L)),
                ),
                erased = false,
            )
        }

        assertEquals(LeftoverGrant.UNKNOWN, f.ender.leftoverGrant(f.realmId, issuedAt = 4L))
    }

    @Test
    fun noEndHere_meansNoLeftover() = runTest {
        val f = Fixture(backgroundScope)
        f.holdKey()
        assertEquals(LeftoverGrant.NO, f.ender.leftoverGrant(f.realmId, issuedAt = 4L))
    }

    @Test
    fun anEndedRealmStaysDown_untilANewKeyArrives() = runTest {
        val f = Fixture(backgroundScope)
        val old = f.holdKey()
        assertFalse(f.ender.isEnded(f.realmId), "no journal")

        f.writeJournal(old)
        assertTrue(f.ender.isEnded(f.realmId), "the ended key is still stored")

        f.holdKey()
        assertFalse(f.ender.isEnded(f.realmId), "⚠ a re-invitation is never held down")
    }

    @Test
    fun anEndedRealmWithNoKeyLeftStaysDown() = runTest {
        val f = Fixture(backgroundScope)
        val old = f.holdKey()
        f.writeJournal(old)
        f.context.deleteData(
            DataId.StringDataId.create(f.proxy.tContext, MemberAuthorityKey.ID, f.realmId),
            WriteOrigin.SYNC_INGEST,
        )

        assertTrue(f.ender.isEnded(f.realmId))
    }

    /** ⚠⚠ A cleanup resumed after a restart, with a new invitation already stored, must leave it alone. */
    @Test
    fun aResumeNeverRemovesANewerInvitation() = runTest {
        val f = Fixture(backgroundScope)
        val old = f.holdKey()
        f.writeJournal(old)
        val new = f.holdKey()

        f.ender.resumeUnfinished()
        runCurrent()

        assertTrue(f.journal()!!.dismissed.get(), "the old key's notice is retired")
        assertEquals(new.toList(), f.stored()?.toList())
        assertNotNull(f.membership())
    }

    @Test
    fun theDeviceThatReadTheRecord_deletesLocallyAndEmitsNothing() = runTest {
        val f = Fixture(backgroundScope)
        f.holdKey()

        f.ender.endRevoked(f.realmId, f.stored()!!, revokedAt = 5L)

        assertNull(f.membership())
        // ⚠⚠ A tombstone keyed by realm id alone would delete a re-invitation another device accepted meanwhile.
        assertEquals(emptyList(), f.deletions.filter { it.second == WriteOrigin.USER }, "nothing is emitted")
        assertTrue(f.journal()!!.cleanedUp.get())
        assertTrue(f.journal()!!.learnedFromRecord.get())
    }

    /** ⚠⚠ A follower may not have pulled a newer invitation, and a fresh tombstone would delete it. */
    @Test
    fun aDeviceFollowingTombstones_cleansUpAndEmitsNone() = runTest {
        val f = Fixture(backgroundScope)
        val key = f.holdKey()

        f.context.deleteData(
            DataId.StringDataId.create(f.proxy.tContext, SharedRealmMembership.ID, f.realmId),
            WriteOrigin.SYNC_INGEST,
        )

        val journal = assertNotNull(f.journal(), "written with the delete, so a crash cannot lose it")
        assertEquals(key.toList(), journal.endedAuthority.get().toList())
        assertFalse(journal.learnedFromRecord.get())

        f.deletions.clear()
        f.ender.resumeUnfinished()
        runCurrent()

        assertNull(f.stored(), "the member key goes too")
        assertTrue(f.journal()!!.cleanedUp.get())
        assertEquals(emptyList(), f.deletions.filter { it.second == WriteOrigin.USER }, "and nothing is emitted")
    }

    @Test
    fun anOwnersMembershipTombstone_endsNothing() = runTest {
        val f = Fixture(backgroundScope)
        f.context.saveData(
            SharedRealmMembership.create(f.proxy.tContext, f.realmId, byteArrayOf(1), SharedRealmMembership.Role.OWNER),
            origin = WriteOrigin.SYNC_INGEST,
        )

        f.context.deleteData(
            DataId.StringDataId.create(f.proxy.tContext, SharedRealmMembership.ID, f.realmId),
            WriteOrigin.SYNC_INGEST,
        )

        assertNull(f.journal())
    }

    /**
     * ⚠ An answer with no record backs off from two minutes, doubling up to an hour: a stop that follows one must be
     * learned within minutes (`drive-shared-placements.md` §17.3 (3)), and a device refused for another reason must not
     * ask on every refusal.
     */
    @Test
    fun anAnsweredRefusalBacksOffFromMinutesToHourly() = runTest {
        val f = Fixture(backgroundScope)
        f.holdKey()
        f.relay.answer = { MemberStanding(f.master.publicKey, null, erased = false) }
        val minute = 60L * 1000L
        fun refuse() {
            f.ender.onRefused(f.realmId)
            runCurrent()
        }

        refuse()
        f.now += 2 * minute - 1
        refuse()
        assertEquals(1, f.relay.asks, "within the first two minutes")
        f.now += 1
        refuse()
        assertEquals(2, f.relay.asks)
        f.now += 4 * minute - 1
        refuse()
        assertEquals(2, f.relay.asks, "then four")
        f.now += 1
        refuse()
        assertEquals(3, f.relay.asks)
        repeat(10) {
            f.now += 60 * minute
            refuse()
        }
        val asked = f.relay.asks
        f.now += 60 * minute - 1
        refuse()
        assertEquals(asked, f.relay.asks, "never more than an hour apart, and never less once there")
        f.now += 1
        refuse()
        assertEquals(asked + 1, f.relay.asks)
    }

    /** A realm that served the device again resets the back-off: a later refusal is asked about at once. */
    @Test
    fun aRealmServingTheDeviceAgain_resetsTheBackOff() = runTest {
        val f = Fixture(backgroundScope)
        f.holdKey()
        f.relay.answer = { MemberStanding(f.master.publicKey, null, erased = false) }
        repeat(6) {
            f.ender.onRefused(f.realmId)
            runCurrent()
            f.now += 60L * 60L * 1000L
        }
        f.ender.onRefused(f.realmId)
        runCurrent()
        val asked = f.relay.asks

        f.registry.onMemberServed(f.realmId)
        f.ender.onRefused(f.realmId)
        runCurrent()
        assertEquals(asked + 1, f.relay.asks, "asked at once")
        f.now += 2L * 60L * 1000L
        f.ender.onRefused(f.realmId)
        runCurrent()
        assertEquals(asked + 2, f.relay.asks, "and backs off from two minutes again")
    }

    /** ⚠⚠ The relay's sweep erased the stopped realm after this device saw the stop: the stop still ends access. */
    @Test
    fun aStopSeenBeforeTheSweep_outlivesAnAnswerWithNoRecord() = runTest {
        val f = Fixture(backgroundScope)
        f.holdKey(issuedAt = 100L)
        f.relay.answer = { f.stopped(at = 200L) }
        assertEquals(MemberRecordStanding.UNDECIDED, f.ender.assess(f.realmId).standing, "seen, waiting on a pull")

        f.relay.answer = { MemberStanding(f.master.publicKey, null, erased = true, realmErased = true) }
        assertEquals(MemberRecordStanding.UNDECIDED, f.ender.assess(f.realmId).standing, "still the stop, still waiting")
        f.completePull()

        val judged = f.ender.assess(f.realmId)
        assertEquals(MemberRecordStanding.REVOKED, judged.standing)
        assertEquals(EndedShare.Reason.STOPPED, judged.reason)
        assertEquals(200L, judged.revokedAt)
    }

    /** A record seen for a key that was since replaced says nothing about the new one. */
    @Test
    fun aStopSeenForAnEarlierKey_endsNothingOnceANewKeyHoldsTheRealm() = runTest {
        val f = Fixture(backgroundScope)
        f.holdKey(issuedAt = 100L)
        f.relay.answer = { f.stopped(at = 200L) }
        f.ender.assess(f.realmId)
        f.holdKey(issuedAt = 300L)
        f.relay.answer = { MemberStanding(f.master.publicKey, null, erased = false) }
        f.completePull()

        assertEquals(MemberRecordStanding.NOT_REVOKED, f.ender.assess(f.realmId).standing)
    }

    /**
     * ⚠⚠ A device with no account never pulls its personal realm, so waiting for a pull kept a stopped share forever
     * (`drive-shared-placements.md` §17.3 (2)). No other device of the user can exist to wait for: it ends at once.
     */
    @Test
    fun aDeviceWithNoAccount_endsAStopWithoutWaitingForAPersonalPull() = runTest {
        val f = Fixture(backgroundScope)
        f.manager.realmRelayRegistered = false
        f.holdKey(issuedAt = 100L)
        f.relay.answer = { f.stopped(at = 200L) }

        f.ender.onRefused(f.realmId)
        runCurrent()

        assertEquals(EndedShare.Reason.STOPPED, f.journal()?.reason?.get())
        assertNull(f.stored(), "the key is gone")
        assertNull(f.membership())
    }

    /** The same device once its personal realm reached the relay waits for the pull, as every other does. */
    @Test
    fun aDeviceThatHasSyncedItsPersonalRealm_stillWaitsForAPull() = runTest {
        val f = Fixture(backgroundScope)
        f.manager.realmRelayRegistered = false
        f.manager.lastSyncTimestamp = 5L
        f.holdKey(issuedAt = 100L)
        f.relay.answer = { f.stopped(at = 200L) }

        assertEquals(MemberRecordStanding.UNDECIDED, f.ender.assess(f.realmId).standing)
    }

    @Test
    fun noAnswerAsksAgainOnTheNextRefusal() = runTest {
        val f = Fixture(backgroundScope)
        f.holdKey()
        f.relay.answer = { null }

        f.ender.onRefused(f.realmId)
        runCurrent()
        f.ender.onRefused(f.realmId)
        runCurrent()

        assertEquals(2, f.relay.asks)
        assertNotNull(f.membership(), "no answer deletes nothing")
    }

    // ---- SL-6 (`shared-realm-lifecycle.md` §6) ----------------------------------------------------------------------

    /** ⚠⚠ A stop the realm's master signed after this key was granted ends access, and the notice says why. */
    @Test
    fun aSignedStopNewerThanTheKey_endsAccessAsStopped() = runTest {
        val f = Fixture(backgroundScope)
        val key = f.holdKey(issuedAt = 100L)
        f.relay.answer = { f.stopped(at = 200L) }
        f.ender.assess(f.realmId)
        f.completePull()

        val judged = f.ender.assess(f.realmId)
        assertEquals(MemberRecordStanding.REVOKED, judged.standing)
        f.ender.endRevoked(f.realmId, judged.key!!, judged.revokedAt ?: 0L, judged.reason)

        assertEquals(EndedShare.Reason.STOPPED, f.journal()?.reason?.get())
        assertEquals(200L, f.journal()?.revokedAt?.toEpochMilliseconds(), "a grant signed before the stop is a leftover")
        assertTrue(f.journal()?.cleanedUp?.get() == true)
        assertEquals(null, f.stored(), "the key is gone: ${key.size}")
    }

    /** ⚠⚠ A stop from before this key's grant (a cancelled one, replayed) ends nothing: this is a later invitation. */
    @Test
    fun aStopOlderThanTheKey_endsNothing() = runTest {
        val f = Fixture(backgroundScope)
        val key = f.holdKey(issuedAt = 300L)
        f.relay.answer = { f.stopped(at = 200L) }
        f.ender.assess(f.realmId)
        f.completePull()

        assertEquals(MemberRecordStanding.NOT_REVOKED, f.ender.assess(f.realmId).standing)
        assertEquals(key.toList(), f.stored()?.toList())
    }

    @Test
    fun aStopSignedByAnotherKey_endsNothing() = runTest {
        val f = Fixture(backgroundScope)
        val key = f.holdKey(issuedAt = 100L)
        val stranger = f.crypto.generateDeviceSigningKeyPair()
        f.relay.answer = {
            MemberStanding(
                f.master.publicKey, null, erased = true,
                realmDeletion = org.tenshu.sync.common.RealmDeletion(
                    f.realmId, 200L,
                    f.crypto.signEd25519(stranger.privateKey, org.tenshu.sync.common.RealmDeletion.message(f.realmId, 200L)),
                ),
            )
        }
        f.ender.assess(f.realmId)
        f.completePull()

        assertEquals(MemberRecordStanding.NOT_REVOKED, f.ender.assess(f.realmId).standing)
        assertEquals(key.toList(), f.stored()?.toList())
    }

    /** §6.1: a leave ends access here at once, with no record, and only for the key that left. */
    @Test
    fun leaving_endsAccessAsLeft() = runTest {
        val f = Fixture(backgroundScope)
        val key = f.holdKey()

        f.ender.endLeft(f.realmId, f.crypto.generateDeviceSigningKeyPair().publicKey)
        assertEquals(key.toList(), f.stored()?.toList(), "another key's leave changes nothing")

        f.ender.endLeft(f.realmId, key)
        assertEquals(EndedShare.Reason.LEFT, f.journal()?.reason?.get())
        assertTrue(f.journal()?.cleanedUp?.get() == true)
        assertEquals(null, f.stored())
        assertEquals(null, f.membership())
    }

    /**
     * ⚠⚠ Finding 10: a leave stamps no time of this device's own. A member clock far ahead of the owner's would otherwise
     * drop the owner's genuine re-invitation after the leave as a leftover; the owner's own revocation time is learnt
     * from the signed record instead.
     */
    @Test
    fun aLeave_judgesALaterGrantByTheOwnersRevocationTime_notThisDevicesClock() = runTest {
        val f = Fixture(backgroundScope)
        val key = f.holdKey()
        f.now = 9_000_000_000L // this device's clock, far ahead of the owner's

        f.ender.endLeft(f.realmId, key)
        assertEquals(0L, f.journal()!!.revokedAt.toEpochMilliseconds(), "no time of this device's own")

        f.relay.answer = { null }
        assertEquals(LeftoverGrant.UNKNOWN, f.ender.leftoverGrant(f.realmId, issuedAt = 6L), "until the owner revoked it")
        f.relay.answer = { f.revoked(it) }
        assertEquals(LeftoverGrant.NO, f.ender.leftoverGrant(f.realmId, issuedAt = 6L), "a re-invitation after the revocation")
        assertEquals(LeftoverGrant.YES, f.ender.leftoverGrant(f.realmId, issuedAt = 4L))
    }

    /** The owner's revocation of a member who left reaches their other devices as a leave. */
    @Test
    fun theOwnersRevocationOfALeaver_showsAsALeaveOnTheirOtherDevices() = runTest {
        val f = Fixture(backgroundScope)
        val key = f.holdKey()
        f.context.saveData(
            org.tenshu.identity.OutboundLeave.create(f.proxy.tContext, f.realmId, key, "ab", ByteArray(1), delivered = true),
            origin = WriteOrigin.SYNC_INGEST,
        )
        f.ender.endRevoked(f.realmId, key, revokedAt = 5L)
        assertEquals(EndedShare.Reason.LEFT, f.journal()?.reason?.get())
    }

    /** ⚠ A leave under an earlier key is not this key's: a re-invited member who is then removed was removed. */
    @Test
    fun aLeaveUnderAnotherKey_leavesTheRemovalARemoval() = runTest {
        val f = Fixture(backgroundScope)
        val key = f.holdKey()
        f.context.saveData(
            org.tenshu.identity.OutboundLeave.create(
                f.proxy.tContext, f.realmId, f.crypto.generateDeviceSigningKeyPair().publicKey, "ab", ByteArray(1), delivered = true,
            ),
            origin = WriteOrigin.SYNC_INGEST,
        )
        f.ender.endRevoked(f.realmId, key, revokedAt = 5L)
        assertEquals(EndedShare.Reason.REMOVED, f.journal()?.reason?.get())
    }
}
