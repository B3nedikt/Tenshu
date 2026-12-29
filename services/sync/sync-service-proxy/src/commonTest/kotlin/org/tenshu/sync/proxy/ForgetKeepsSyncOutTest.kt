package org.tenshu.sync.proxy

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.SyntheticTestData
import org.tenshu.core.entity.Entity
import org.tenshu.core.TString
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.sync.common.SyncManager
import org.tenshu.sync.proxy.CatchUpFixture.Answer
import org.tenshu.sync.proxy.impl.ForgetThisDeviceImplementation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Forgetting a device empties the store under a scheduler that is still running. A cycle that ran
 * across it would judge the emptied store and delete the realm's files on every device.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ForgetKeepsSyncOutTest {

    /** Written back, the old cursor makes an emptied store read as one that has pulled its history. */
    @Test
    fun aPullThatFailsNeverWritesBackTheCursorItStartedFrom() = runTest {
        for (merged in listOf(true, false)) {
            val f = pulledTo(500L, merged)
            f.onForwardRequest = {
                f.syncManager.lastSyncTimestamp = 0L
                f.syncManager.lastTombstoneSyncTimestamp = 0L
            }
            f.forward += Answer.Fails
            f.blockLane += Answer.Fails
            f.tombstoneLane += Answer.Fails

            f.scheduler.tickOnce()

            assertEquals(0L, f.syncManager.lastSyncTimestamp, "blocks, merged lane: $merged")
            assertEquals(0L, f.syncManager.lastTombstoneSyncTimestamp, "tombstones, merged lane: $merged")
        }
    }

    @Test
    fun whileQuiet_endsTheRunningCycle_andKeepsTheNextOneOutUntilItIsDone() = runTest {
        val f = pulledTo(500L)
        var cycles = 0
        var ended = false
        f.scheduler.addMaintenanceHook {
            if (++cycles == 1) try { awaitCancellation() } finally { ended = true }
        }
        val running = launch { f.scheduler.drainNow() }
        runCurrent()
        assertEquals(1, cycles, "precondition: a cycle is in flight")

        f.scheduler.whileQuiet {
            assertTrue(ended, "the running cycle was over before the block began")
            launch { f.scheduler.drainNow() }
            runCurrent()
            assertEquals(1, cycles, "no cycle starts inside the block")
        }
        runCurrent()

        assertEquals(2, cycles, "the waiting cycle runs afterwards")
        assertTrue(running.isCompleted && !running.isCancelled, "its caller sees a cycle with nothing done")
    }

    /** The loop's own wait is up to half a minute; a device paired again must not sit in it. */
    @Test
    fun whileQuiet_wakesTheLoopWhenItIsDone() = runTest {
        val f = pulledTo(500L)
        var cycles = 0
        f.scheduler.addMaintenanceHook { cycles++ }
        f.scheduler.start()
        runCurrent()
        val before = cycles

        f.scheduler.whileQuiet { }
        runCurrent()

        assertEquals(before + 1, cycles, "a cycle ran without any time passing")
        f.scheduler.stopAndAwait()
    }

    /** Stopped after the retirement, a forget would leave cycles running on an emptied store. */
    @Test
    fun aForgetCancelledAfterTheRetirementStillFinishes() = runTest {
        val f = pulledTo(500L)
        val oldDevice = f.syncManager.currentDeviceId
        val inWipe = CompletableDeferred<Unit>()
        val goOn = CompletableDeferred<Unit>()
        val manager = object : SyncManager by f.syncManager {
            override suspend fun wipeLocalStore(): Boolean {
                inWipe.complete(Unit)
                goOn.await()
                return true
            }
        }
        val forgetting = launch { forget(f, manager) }
        inWipe.await()
        forgetting.cancel()
        goOn.complete(Unit)
        forgetting.join()

        assertFalse(oldDevice == f.syncManager.currentDeviceId, "the identity was replaced")
    }

    @Test
    fun forgetRetiresWhileSyncRuns_andWipesAndChangesIdentityWhileItIsQuiet() = runTest {
        val f = pulledTo(500L)
        val log = mutableListOf<String>()
        var quiet = false
        val oldDevice = f.syncManager.currentDeviceId
        val manager = object : SyncManager by f.syncManager {
            override suspend fun wipeLocalStore(): Boolean {
                log += "wipe quiet=$quiet"
                return f.syncManager.wipeLocalStore()
            }
            override fun forgetThisDevice() {
                log += "identity quiet=$quiet"
                f.syncManager.forgetThisDevice()
            }
        }
        forget(f, manager, revoke = { log += "retire quiet=$quiet" }) { block ->
            f.scheduler.whileQuiet { quiet = true; try { block() } finally { quiet = false } }
        }

        assertEquals(listOf("retire quiet=false", "wipe quiet=true", "identity quiet=true"), log)
        assertFalse(oldDevice == f.syncManager.currentDeviceId)
    }

    /** Pairing back into the same realm would send it: the queue's realm check passes. */
    @Test
    fun aDeleteQueuedWhileTheStoreIsWipedIsNotLeftToBeSent() = runTest {
        val f = pulledTo(500L)
        val observer = f.components.syncObserver
        var queued = 0
        val manager = object : SyncManager by f.syncManager {
            override suspend fun wipeLocalStore(): Boolean {
                observer.emit("a-live-file", "tenshu/entity")
                queued = f.proxy.sessionContext.pendingTombstoneCount()
                return true
            }
        }
        forget(f, manager)

        assertEquals(1, queued, "precondition: the delete was queued after the first purge")
        assertEquals(0, f.proxy.sessionContext.pendingTombstoneCount())
    }

    /**
     * Held while the realm was locked, a save is the wiped store's. The next unlock edge would
     * otherwise replay it into whichever realm is paired next.
     */
    @Test
    fun aSaveHeldWhileLockedIsNotSentToTheRealmPairedNext() = runTest {
        for (discards in listOf(false, true)) {
            val f = pulledTo(500L)
            val observer = f.components.syncObserver
            f.syncManager.lock()
            f.proxy.sessionContext.saveData(f.entity("held-while-locked.txt"))
            observer.awaitEmitIdle()
            assertEquals(0, f.proxy.sessionContext.pendingBlockCount(), "precondition: held, not sealed")

            // Through the scheduler, as the operation factory reaches it.
            forget(
                f, f.syncManager,
                discardHeldWork = if (discards) f.scheduler::discardHeldWork else { { 0 } },
                whileQuiet = { f.scheduler.whileQuiet(it) },
            )
            f.syncManager.initialize("mock phrase")
            // What the scheduler's unlock edge runs (`initSyncService`'s `onEnabled`).
            assertTrue(observer.sealHeldSaves())
            observer.replayHeldContent()
            observer.awaitEmitIdle()

            assertEquals(if (discards) 0 else 1, f.proxy.sessionContext.pendingBlockCount(), "dropped: $discards")
        }
    }

    /** What the device saves after the forget is the new store's, and goes to the next realm. */
    @Test
    fun aSaveMadeAfterTheForgetStillGoesToTheRealmPairedNext() = runTest {
        val f = pulledTo(500L)
        val observer = f.components.syncObserver
        f.syncManager.lock()
        forget(f, f.syncManager, discardHeldWork = f.scheduler::discardHeldWork, whileQuiet = { f.scheduler.whileQuiet(it) })
        f.proxy.sessionContext.saveData(f.entity("saved-after.txt"))
        observer.awaitEmitIdle()

        f.syncManager.initialize("mock phrase")
        // What the scheduler's unlock edge runs (`initSyncService`'s `onEnabled`).
        assertTrue(observer.sealHeldSaves())
        observer.replayHeldContent()
        observer.awaitEmitIdle()

        assertEquals(1, f.proxy.sessionContext.pendingBlockCount())
    }

    private fun CatchUpFixture.entity(name: String) = Entity.create<SyntheticTestData>(
        context = proxy.tContext,
        composite = SyntheticTestData.Factory.create(proxy.tContext, name = name, value = 1L),
        properties = emptyMap(),
    )

    private suspend fun TestScope.pulledTo(cursor: Long, merged: Boolean = true): CatchUpFixture =
        CatchUpFixture.create(this, wireMergedLane = merged).also {
            it.syncManager.realmRelayRegistered = true
            it.syncManager.lastSyncTimestamp = cursor
            it.syncManager.lastTombstoneSyncTimestamp = cursor
            it.syncManager.backfillCursor = 0L
        }

    private suspend fun forget(
        f: CatchUpFixture,
        manager: SyncManager,
        revoke: () -> Unit = {},
        discardHeldWork: () -> Int = { 0 },
        whileQuiet: suspend (suspend () -> Data) -> Data = { it() },
    ) {
        var now = 0L
        ForgetThisDeviceImplementation(
            syncManager = manager,
            revokeDevice = { _ -> Revoke(revoke) },
            nowMs = { now += 150L; now },
            whileSyncIsQuiet = whileQuiet,
            discardHeldWork = discardHeldWork,
        ).execute<TString>(
            sessionContext = f.proxy.sessionContext,
            operationContext = null,
            implementationFactory = f.proxy.sessionContext.implementationFactory,
            caller = null,
            params = null,
        )
    }

    private class Revoke(private val onRun: () -> Unit) : AsyncOperationImplementation {
        @Suppress("UNCHECKED_CAST")
        override suspend fun <T : Data?> execute(
            sessionContext: SessionContext,
            operationContext: OperationContext?,
            implementationFactory: OperationImplementationFactory,
            caller: Any?,
            params: Map<String, Data>?,
        ): T {
            onRun()
            return null as T
        }
    }
}

/** How many sealed blocks are waiting to be pushed. */
private fun org.tenshu.core.common.proxy.SessionContext.pendingBlockCount(): Int {
    val ref = org.tenshu.core.common.proxy.ArrayDatabaseReference(
        arrayId = org.tenshu.core.entity.DataId.RelationDataId.create(
            context = context,
            type = org.tenshu.sync.SyncBlock.ID,
            relationId = org.tenshu.sync.SyncService.Collections.PENDING_BLOCKS,
        ),
        isEntity = false,
        elementSchemaId = org.tenshu.sync.SyncBlock.ID,
    )
    return database.getArrayData(ref)?.toList()?.size ?: 0
}
