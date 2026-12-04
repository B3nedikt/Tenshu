package org.tenshu.sync.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.relation.installRelationMaintainer
import org.tenshu.core.common.security.ownerIdForMasterPublicKey
import org.tenshu.core.entity.DataId
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.identity.OwnedRealmMaster
import org.tenshu.identity.RealmStop
import org.tenshu.identity.SharedRealmMembership
import org.tenshu.identity.common.identityServiceCommonModule
import org.tenshu.sync.common.MemberStanding
import org.tenshu.sync.common.RealmContext
import org.tenshu.sync.common.RealmDeletion
import org.tenshu.sync.common.RealmStopAnswer
import org.tenshu.sync.common.ShareRecordEvidence
import org.tenshu.sync.common.SyncRelay
import org.tenshu.sync.common.syncServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * ⚠⚠ The owner side holds to "a relay can withhold a stop, never invent one" (independent review, 2026-11-25): an
 * owner device deletes its copy and tombstones its custody rows only on an erasure the stop route itself confirmed,
 * and never revives a stop it cancelled on the relay's word.
 */
class SharedRealmStopperTest {

    private class LyingRelay(inner: SyncRelay) : SyncRelay by inner {
        var standing: MemberStanding? = null
        var stopAnswer: RealmStopAnswer = RealmStopAnswer.Failed
        var stopPosts = 0

        /** The one relay both owner devices of a two-device test cancel at: only the first cancel lifts the hold. */
        var cancels: CancelCounter? = null

        var cancelAnswer = org.tenshu.sync.common.RealmStopCancelAnswer.FAILED

        override suspend fun cancelSharedRealmStop(cancel: org.tenshu.sync.common.RealmDeletionCancel) =
            cancels?.answer() ?: cancelAnswer

        override suspend fun realmStanding(realmId: String, memberAuthorityPublicKey: ByteArray?, masterPublicKey: ByteArray?) =
            standing

        override suspend fun stopSharedRealm(deletion: RealmDeletion, shareRecord: ShareRecordEvidence?): RealmStopAnswer {
            stopPosts++
            return stopAnswer
        }
    }

    /** The relay's cancel route as both owner devices see it. */
    private class CancelCounter(var liftedAlready: Boolean = false) {
        var posts = 0
        fun answer(): org.tenshu.sync.common.RealmStopCancelAnswer {
            posts++
            if (liftedAlready) return org.tenshu.sync.common.RealmStopCancelAnswer.ALREADY_CANCELLED
            liftedAlready = true
            return org.tenshu.sync.common.RealmStopCancelAnswer.CANCELLED
        }
    }

    private class Fixture(
        scope: kotlinx.coroutines.CoroutineScope,
        sharedMaster: SyncCryptoManager.KeyPair? = null,
        val grace: Long = 600_000L,
        rank: Int = 0,
    ) {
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
        val master = sharedMaster ?: crypto.generateDeviceSigningKeyPair()
        var now = 1_000_000L
        var restores = 0
        val realmId = ownerIdForMasterPublicKey(master.publicKey)
        val relay = LyingRelay(MockSyncRelay(proxy.tContext, simulateLatency = false))
        var locallyDeleted = 0
        val stopper = SharedRealmStopper(
            executionContext = context,
            cryptoManager = crypto,
            realmRegistry = registry,
            relay = relay,
            restore = { restores++ },
            deleteRealmRowsLocally = { locallyDeleted++ },
            scope = scope,
            nowMs = { now },
            undoTakeoverGraceMs = grace,
            takeoverRank = { rank },
        )

        /** One complete personal pull, begun and finished now. */
        fun completePull() = registry.personalPulls.finish(registry.personalPulls.begin(), complete = true)

        /** [other]'s row reaches this device by sync. */
        fun receive(other: Fixture) = saveStop(other.stop()!!.deletedAt.toEpochMilliseconds(), other.stop()!!.state.get())

        init {
            context.saveData(OwnedRealmMaster.create(proxy.tContext, realmId, master.publicKey, master.privateKey))
            context.saveData(SharedRealmMembership.create(proxy.tContext, realmId, byteArrayOf(1), SharedRealmMembership.Role.OWNER))
        }

        fun deletion(at: Long) = RealmDeletion(realmId, at, crypto.signEd25519(master.privateKey, RealmDeletion.message(realmId, at)))

        fun saveStop(at: Long, state: String) =
            context.saveData(RealmStop.create(proxy.tContext, realmId, at, deletion(at).signature, at + 10L, state))

        fun stop(): RealmStop? =
            context.database.getData(DataId.StringDataId.create(proxy.tContext, RealmStop.ID, realmId)) as? RealmStop

        fun ownedMaster() =
            context.database.getData(DataId.StringDataId.create(proxy.tContext, OwnedRealmMaster.ID, realmId))

        fun erasedStanding(at: Long) = MemberStanding(master.publicKey, null, erased = true, realmDeletion = deletion(at))

        /** This device's runtime for the realm is up, as on an owner device that did not make the stop. */
        fun registerRuntime() = registry.register(
            RealmContext(
                ownerId = realmId,
                deviceId = manager.currentDeviceId,
                derivedKeys = SyncCryptoManager.DerivedKeys(
                    sharedIdentityKey = ByteArray(32) { 0x33 },
                    sharedVolumeKey = ByteArray(32) { 0x44 },
                ),
                deviceSigningKeyPair = crypto.generateDeviceSigningKeyPair(),
                masterKeyPair = master,
            ),
            relay,
        )
    }

    // ---- finding 6: the owner side of an erasure by closure ---------------------------------------------------------

    /**
     * ⚠⚠ Finding 6: an owner's closure erased the share on its master proof, with no stop. The relay has no stop to serve,
     * only `realmErased`. The device must end the share (a synced `erased` stop, its copy and custody gone) rather than
     * keep it live and retry for good.
     */
    @Test
    fun aShareErasedByAClosure_withNoStop_endsOnThisDevice() = runTest {
        val f = Fixture(backgroundScope)
        f.registerRuntime()
        f.relay.standing = MemberStanding(f.master.publicKey, null, erased = false, realmErased = true)

        f.stopper.checkOne(f.realmId)

        val stop = assertNotNull(f.stop())
        assertEquals(RealmStop.State.RELEASED, stop.state.get(), "synced, so every owner device ends its copy")
        // ⚠⚠ Nothing signed, nothing posted: a deletion signed on the relay's unsigned word would reach the relay through
        // commerce's release, and members delete their copies on a genuine one (R6).
        assertEquals(0, stop.signature.get().size)
        assertEquals(0, f.relay.stopPosts)
        assertFalse(f.registry.isRegistered(f.realmId))
        assertEquals(1, f.locallyDeleted)
        assertNull(f.ownedMaster(), "no commerce wired here, so nothing keeps the master")
    }

    @Test
    fun aRealmTheRelayDoesNotCallErased_staysLive() = runTest {
        val f = Fixture(backgroundScope)
        f.relay.standing = MemberStanding(f.master.publicKey, null, erased = false, realmErased = false)

        f.stopper.checkOne(f.realmId)

        assertNull(f.stop())
        assertNotNull(f.ownedMaster())
        assertEquals(0, f.locallyDeleted)
    }

    /** ⚠ A stop in flight is never overridden by the closure branch: an undo there goes its own way. */
    @Test
    fun aClosureErasureNeverOverridesAnUndoInFlight() = runTest {
        val f = Fixture(backgroundScope)
        f.saveStop(500L, RealmStop.State.HOLDING)
        f.relay.standing = MemberStanding(f.master.publicKey, null, erased = false, realmErased = true)

        f.stopper.checkOne(f.realmId)

        assertEquals(RealmStop.State.HOLDING, f.stop()?.state?.get())
        assertEquals(0, f.locallyDeleted)
    }

    /** A held stop whose realm a closure erased: the stop route's own `erased` for that deletion ends it. */
    @Test
    fun aHeldStopWhoseRealmAClosureErased_endsOnTheStopRoutesErased() = runTest {
        val f = Fixture(backgroundScope)
        f.saveStop(500L, RealmStop.State.HOLDING)
        f.relay.standing = MemberStanding(f.master.publicKey, null, erased = false, realmDeletion = f.deletion(500L), realmErased = true)
        f.relay.stopAnswer = RealmStopAnswer.Erased(500L)

        f.stopper.checkOne(f.realmId)

        assertTrue(RealmStop.State.isErased(f.stop()?.state?.get()))
        assertEquals(1, f.locallyDeleted)
    }

    /**
     * ⚠⚠ Finding 10: the cancel route's `410` is unsigned. Only the stop route's `erased` for the row's own deletion
     * deletes anything (§6.4); otherwise the hold stands and the next cycle asks again.
     */
    @Test
    fun aCancelAnsweredErased_deletesNothingUntilTheStopRouteConfirms() = runTest {
        val f = Fixture(backgroundScope)
        f.saveStop(500L, RealmStop.State.HOLDING)
        f.relay.cancelAnswer = org.tenshu.sync.common.RealmStopCancelAnswer.ERASED
        f.relay.stopAnswer = RealmStopAnswer.Holding(500L, 510L)

        f.stopper.undo(f.realmId)

        assertEquals(RealmStop.State.HOLDING, f.stop()?.state?.get())
        assertNotNull(f.ownedMaster())
        assertEquals(0, f.locallyDeleted)

        f.relay.stopAnswer = RealmStopAnswer.Erased(500L)
        val refused = runCatching { f.stopper.undo(f.realmId) }
        assertTrue(refused.exceptionOrNull() is SharedRealmGrantException, "the undo says the folder was erased")
        assertTrue(RealmStop.State.isErased(f.stop()?.state?.get()))
        assertEquals(1, f.locallyDeleted)
    }

    // ---- finding 2: an undo on two owner devices ----------------------------------------------------------------

    /**
     * ⚠⚠ Finding 2 of the share lifecycle's final review. Device B receives A's synced `cancelling`, then `restoring`,
     * before A's rotation rows. Taking either for its own step, B would revoke and rotate again from the same key and fork
     * it. Only A, whose cancel lifted the hold, restores; B leaves both alone.
     */
    @Test
    fun twoOwnerDevices_onlyTheOneWhoseCancelLiftedTheHold_restores() = runTest {
        val a = Fixture(backgroundScope)
        val b = Fixture(backgroundScope, sharedMaster = a.master)
        val relay = CancelCounter()
        a.relay.cancels = relay
        b.relay.cancels = relay
        a.saveStop(500L, RealmStop.State.HOLDING)
        b.saveStop(500L, RealmStop.State.HOLDING)

        a.saveStop(500L, RealmStop.State.CANCELLING)
        b.receive(a)
        b.stopper.checkOne(b.realmId)
        assertEquals(0, relay.posts, "B never sends A's cancel")
        a.saveStop(500L, RealmStop.State.RESTORING)
        b.receive(a)
        b.completePull()
        b.stopper.checkOne(b.realmId)
        assertEquals(0, b.restores, "B never restores A's undo")

        a.saveStop(500L, RealmStop.State.HOLDING)
        a.stopper.undo(a.realmId)
        assertEquals(1, a.restores, "A's own fresh undo restores at once")
        assertEquals(RealmStop.State.CANCELLED, a.stop()?.state?.get())
        b.receive(a)
        b.now += b.grace * 2
        repeat(2) {
            b.completePull()
            b.stopper.checkOne(b.realmId)
        }
        assertEquals(0, b.restores, "and the finished undo reaches B as done")
        assertEquals(1, relay.posts)
    }

    /**
     * ⚠ A device whose own `cancelling` stood still past the grace (offline mid-undo) may have been taken over meanwhile:
     * once the relay confirms, it restores only after a complete personal pull begun at the confirmation.
     */
    @Test
    fun aStaleOwnUndo_restoresOnlyAfterACompletePull() = runTest {
        val a = Fixture(backgroundScope)
        val relay = CancelCounter()
        a.saveStop(500L, RealmStop.State.HOLDING)
        a.stopper.undo(a.realmId)
        assertEquals(RealmStop.State.CANCELLING, a.stop()?.state?.get(), "offline: the cancel stays queued")

        a.now += a.grace
        a.relay.cancels = relay
        a.stopper.checkOne(a.realmId)
        assertEquals(RealmStop.State.RESTORING, a.stop()?.state?.get())
        a.stopper.checkOne(a.realmId)
        assertEquals(0, a.restores)

        a.completePull()
        a.stopper.checkOne(a.realmId)
        assertEquals(1, a.restores)
    }

    /** ⚠⚠ Both devices press *Undo*: both send the cancel, and only the one whose cancel lifted the hold restores. */
    @Test
    fun twoOwnerDevicesBothUndoing_onlyTheFirstConfirmedRestores() = runTest {
        val a = Fixture(backgroundScope)
        val b = Fixture(backgroundScope, sharedMaster = a.master)
        val relay = CancelCounter()
        a.relay.cancels = relay
        b.relay.cancels = relay
        a.saveStop(500L, RealmStop.State.HOLDING)
        b.saveStop(500L, RealmStop.State.HOLDING)

        a.stopper.undo(a.realmId)
        b.stopper.undo(b.realmId)
        a.completePull()
        b.completePull()
        a.stopper.checkOne(a.realmId)
        b.stopper.checkOne(b.realmId)

        assertEquals(1, a.restores)
        assertEquals(0, b.restores, "the relay told B an earlier cancel lifted the hold")
        assertEquals(RealmStop.State.CANCELLING, b.stop()?.state?.get(), "B waits for A's row")
    }

    /**
     * The other half: a device that owned the step crashed or lost the relay's reply. Another device takes it over, but
     * only once it stood still for the grace and a complete personal pull begun after the grace still shows it.
     */
    @Test
    fun aStuckRestoringRow_isTakenOver_onlyAfterTheGraceAndALaterCompletePull() = runTest {
        val b = Fixture(backgroundScope)
        b.saveStop(500L, RealmStop.State.RESTORING)

        b.stopper.checkOne(b.realmId)
        b.completePull()
        b.now += b.grace - 1
        b.stopper.checkOne(b.realmId)
        assertEquals(0, b.restores, "inside the grace")

        b.now += 1
        val inFlight = b.registry.personalPulls.begin()
        b.stopper.checkOne(b.realmId)
        b.registry.personalPulls.finish(inFlight, complete = true)
        b.stopper.checkOne(b.realmId)
        assertEquals(0, b.restores, "a pull already in flight when the grace ended does not count")

        b.completePull()
        b.stopper.checkOne(b.realmId)
        assertEquals(1, b.restores)
        assertEquals(RealmStop.State.CANCELLED, b.stop()?.state?.get())
    }

    /**
     * ⚠⚠ From the review of finding 2: two devices taking over the same stuck step cross one grace together and would both
     * restore. Takeovers are staggered by each device's rank, so the second's pull brings the first's finished undo.
     */
    @Test
    fun twoDevicesTakingOverAStuckStep_areStaggeredByRank() = runTest {
        val b = Fixture(backgroundScope, rank = 0)
        val c = Fixture(backgroundScope, sharedMaster = b.master, rank = 1)
        for (f in listOf(b, c)) {
            f.saveStop(500L, RealmStop.State.RESTORING)
            f.stopper.checkOne(f.realmId)
            f.now += f.grace
            f.stopper.checkOne(f.realmId)
            f.completePull()
            f.stopper.checkOne(f.realmId)
        }
        assertEquals(1, b.restores, "the first device takes over after one grace")
        assertEquals(0, c.restores, "the second does not yet")

        c.receive(b)
        c.now += c.grace
        repeat(2) {
            c.completePull()
            c.stopper.checkOne(c.realmId)
        }
        assertEquals(0, c.restores, "and then finds the undo finished")
    }

    /** A `cancelling` whose confirmer lost the reply: taken over, the relay's "already cancelled" then means nobody restored. */
    @Test
    fun aStuckCancellingRow_isTakenOver_andRestoredAfterItsOwnPull() = runTest {
        val b = Fixture(backgroundScope)
        b.relay.cancels = CancelCounter(liftedAlready = true)
        b.saveStop(500L, RealmStop.State.CANCELLING)
        b.stopper.checkOne(b.realmId)
        b.now += b.grace
        b.stopper.checkOne(b.realmId)
        assertEquals(0, b.relay.cancels!!.posts)

        b.completePull()
        b.stopper.checkOne(b.realmId)
        assertEquals(1, b.relay.cancels!!.posts)
        assertEquals(RealmStop.State.RESTORING, b.stop()?.state?.get())
        assertEquals(0, b.restores)

        b.completePull()
        b.stopper.checkOne(b.realmId)
        assertEquals(1, b.restores)
    }

    @Test
    fun aCancelledStopReServedAsErased_changesNothing() = runTest {
        val f = Fixture(backgroundScope)
        f.saveStop(500L, RealmStop.State.CANCELLED)
        f.relay.standing = f.erasedStanding(500L)
        f.relay.stopAnswer = RealmStopAnswer.Erased(500L)

        f.stopper.checkOne(f.realmId)

        assertEquals(RealmStop.State.CANCELLED, f.stop()?.state?.get())
        assertNotNull(f.ownedMaster(), "the master stays")
        assertEquals(0, f.locallyDeleted, "no copy deleted")
    }

    @Test
    fun aCancelledStopReServedAsHolding_doesNotTakeTheShareDown() = runTest {
        val f = Fixture(backgroundScope)
        f.saveStop(500L, RealmStop.State.CANCELLED)
        f.relay.standing = MemberStanding(f.master.publicKey, null, erased = false, realmDeletion = f.deletion(500L))

        f.stopper.checkOne(f.realmId)

        assertEquals(RealmStop.State.CANCELLED, f.stop()?.state?.get())
        assertEquals(0, f.relay.stopPosts, "a cancelled stop is never posted again")
    }

    /**
     * ⚠⚠ The relay re-runs its member-device purge only on a re-post. A first post that recorded the hold and then
     * failed mid-purge leaves this device learning of the hold from `standing`; it must post it again, and keep doing so
     * on every check of the hold, or a member device the purge missed reads until the erasure.
     */
    @Test
    fun aHoldLearnedFromStanding_isPostedAgain_soTheRelayRetriesItsPurge() = runTest {
        val f = Fixture(backgroundScope)
        f.relay.standing = MemberStanding(f.master.publicKey, null, erased = false, realmDeletion = f.deletion(500L))
        f.relay.stopAnswer = RealmStopAnswer.Holding(500L, 510L)

        f.stopper.checkOne(f.realmId)

        assertEquals(RealmStop.State.HOLDING, f.stop()?.state?.get(), "the hold is adopted")
        assertEquals(1, f.relay.stopPosts, "the adopted hold was posted again")

        f.stopper.checkOne(f.realmId)

        assertEquals(2, f.relay.stopPosts, "a known hold is posted again on the next check too")
        assertEquals(RealmStop.State.HOLDING, f.stop()?.state?.get())
    }

    /**
     * ⚠⚠ Codex: a stop another owner device made arrives here as its synced row, possibly while this device's runtime is
     * up. The `standing` check that then finds nothing new must still take the realm down.
     */
    @Test
    fun aSyncedHoldOnARunningRealm_isTakenDownByTheCheck() = runTest {
        val f = Fixture(backgroundScope)
        f.registerRuntime()
        f.saveStop(500L, RealmStop.State.HOLDING)
        f.relay.standing = MemberStanding(f.master.publicKey, null, erased = false, realmDeletion = f.deletion(500L))
        f.relay.stopAnswer = RealmStopAnswer.Holding(500L, 510L)
        assertTrue(f.registry.isRegistered(f.realmId))

        f.stopper.checkOne(f.realmId)

        assertFalse(f.registry.isRegistered(f.realmId), "the stopped realm no longer runs here")
    }

    /** ⚠⚠ And without waiting for the daily `standing` check: the next sync cycle takes it down. */
    @Test
    fun aSyncedHoldOnARunningRealm_isTakenDownOnTheNextCycle() = runTest {
        val f = Fixture(backgroundScope)
        f.registerRuntime()
        f.saveStop(500L, RealmStop.State.HOLDING)

        f.stopper.onSyncCycle()

        assertFalse(f.registry.isRegistered(f.realmId), "the stopped realm no longer runs here")
    }

    /** ⚠ Not while `restoring`: the restore itself re-registers the realm. */
    @Test
    fun aRestoringRealm_staysRegisteredOnTheCycle() = runTest {
        val f = Fixture(backgroundScope)
        f.registerRuntime()
        f.saveStop(500L, RealmStop.State.RESTORING)

        f.stopper.onSyncCycle()

        assertTrue(f.registry.isRegistered(f.realmId))
    }

    /**
     * ⚠⚠ Codex: another owner device saw the erasure and commerce confirmed, so the row reaches this device already
     * `released`. This device must still delete its own copy, once.
     */
    @Test
    fun aReleasedRowFromAnotherOwnerDevice_stillDeletesThisDevicesCopy_once() = runTest {
        val f = Fixture(backgroundScope)
        f.saveStop(500L, RealmStop.State.RELEASED)

        f.stopper.onSyncCycle()
        testScheduler.runCurrent()

        assertEquals(1, f.locallyDeleted, "this device's copy is deleted")
        assertNull(f.ownedMaster(), "and the custody with it")

        f.stopper.onSyncCycle()
        testScheduler.runCurrent()
        assertEquals(1, f.locallyDeleted, "once per process, not every cycle")
    }

    /** ⚠⚠ And `erased` after the device that saw it first already tombstoned the master: no release is left to retry. */
    @Test
    fun anErasedRowWhoseMasterIsAlreadyGone_stillDeletesThisDevicesCopy() = runTest {
        val f = Fixture(backgroundScope)
        f.saveStop(500L, RealmStop.State.ERASED)
        f.context.deleteData(DataId.StringDataId.create(f.proxy.tContext, OwnedRealmMaster.ID, f.realmId))

        f.stopper.onSyncCycle()
        testScheduler.runCurrent()

        assertEquals(1, f.locallyDeleted)
    }

    /** ⚠⚠ `erased` alone is an unsigned flag: the stop route must confirm it before anything is deleted. */
    @Test
    fun anUnconfirmedErasedFlag_deletesNothing() = runTest {
        val f = Fixture(backgroundScope)
        f.saveStop(500L, RealmStop.State.HOLDING)
        f.relay.standing = f.erasedStanding(500L)
        f.relay.stopAnswer = RealmStopAnswer.Holding(500L, 510L)

        f.stopper.checkOne(f.realmId)

        assertEquals(1, f.relay.stopPosts, "it asked the stop route")
        assertEquals(RealmStop.State.HOLDING, f.stop()?.state?.get())
        assertNotNull(f.ownedMaster())
        assertEquals(0, f.locallyDeleted)
    }

    @Test
    fun aConfirmedErasure_deletesTheCopyAndTheCustody() = runTest {
        val f = Fixture(backgroundScope)
        f.saveStop(500L, RealmStop.State.HOLDING)
        f.relay.standing = f.erasedStanding(500L)
        f.relay.stopAnswer = RealmStopAnswer.Erased(500L)

        f.stopper.checkOne(f.realmId)

        assertTrue(RealmStop.State.isErased(f.stop()?.state?.get()))
        assertNull(f.ownedMaster(), "no commerce wired here, so nothing keeps the master")
        assertEquals(1, f.locallyDeleted)
    }
}
