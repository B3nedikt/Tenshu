package org.tenshu.sync.proxy

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import org.tenshu.core.Data
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.sync.PollPendingGrants
import org.tenshu.sync.common.SyncManager
import org.tenshu.sync.common.SyncRelay

/**
 * Reads the grant mailbox from the sync cycle, so a device acts on it with no sharing screen open:
 * an owner processes acceptances and key requests, and a member picks up a rotated key
 * (`shared-realm-lifecycle.md` SL-1).
 *
 * ⚠ A poll anyone else ran counts, so Control's own 30-second loop does not double the requests.
 * ⚠⚠ The poll runs **beside** the tick, never inside it. A grant operation can hold [grantOps] while it
 * waits for the tick: "Forget this device" polls for a tombstone only a tick can push. A tick that
 * waited on that lock would stall it until it gave up and dropped the tombstone.
 *
 * [onSyncCycle] runs under the scheduler's tick lock, so only the running poll crosses threads.
 */
internal class BackgroundGrantPoll(
    private val grantOps: Mutex,
    private val pollsRun: () -> Long,
    private val nowMs: () -> Long,
    private val isUnlocked: () -> Boolean,
    private val hasGrantableContact: () -> Boolean,
    private val poll: suspend () -> Unit,
    private val scope: CoroutineScope,
    private val intervalMs: Long = INTERVAL_MS,
) {
    @kotlin.concurrent.Volatile
    private var seenRuns = 0L
    private var lastPollAtMs: Long? = null
    private var running: Job? = null

    fun onSyncCycle() {
        if (running?.isActive == true) return
        val now = nowMs()
        val runs = pollsRun()
        if (runs != seenRuns) {
            seenRuns = runs
            lastPollAtMs = now
        }
        val elapsed = lastPollAtMs?.let { now - it }
        if (elapsed != null && elapsed in 0 until intervalMs) return
        if (grantOps.isLocked) return
        // ⚠ Contact first: a host derives its key from the phrase on each read, and a device with
        // nobody to poll for stays "due" on every tick.
        if (!hasGrantableContact() || !isUnlocked()) return
        // ⚠ Before the call, so a poll that throws waits out the interval rather than retrying every tick.
        lastPollAtMs = now
        running = scope.launch {
            try {
                poll()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                println("BackgroundGrantPoll -> poll failed (next interval retries): ${e.message}")
            } finally {
                seenRuns = pollsRun()
            }
        }
    }

    companion object {
        const val INTERVAL_MS: Long = 30_000L
    }
}

/** Registers the poll on [scheduler]. Outside `initSyncService`, which is at the size D8 will not dex. */
internal fun ExecutionContext.installBackgroundGrantPoll(
    scheduler: SyncScheduler,
    realmRegistry: RealmRegistry,
    syncManager: SyncManager,
    nowMs: () -> Long,
    scope: CoroutineScope,
    cryptoManager: SyncCryptoManager,
    personalRelay: SyncRelay?,
    fileDatabase: FileDatabase?,
    grantedRelayFactory: (org.tenshu.sync.common.RealmContext) -> SyncRelay?,
    mergerRegistry: org.tenshu.sync.common.SemanticMergerRegistry,
) {
    // Here rather than in `initSyncService`, which is at the size D8 will not dex.
    if (personalRelay != null && realmRegistry.sharedRealmEnder == null) {
        realmRegistry.sharedRealmEnder = SharedRealmEnder(
            this, syncManager, cryptoManager, realmRegistry, personalRelay, fileDatabase, scope, nowMs,
        )
    }
    // SL-7: a member's folder whose owner closed their account (`shared-realm-lifecycle.md` §7.2). Shown, never deleted.
    if (personalRelay != null && realmRegistry.shareAvailability == null) {
        val tracker = ShareAvailabilityTracker(
            relay = personalRelay,
            trustedIssuerKeys = ShareAvailabilityTracker::trustedCommerceIssuerKeys,
            verify = cryptoManager::verifyEd25519,
            memberRealms = { realmRegistry.sharedRealmEnder?.memberRealms().orEmpty() },
            scope = scope,
            nowMs = nowMs,
            isForgetting = { realmRegistry.isForgetting },
        )
        realmRegistry.shareAvailability = tracker
        scheduler.addSyncCycleHook { if (syncManager.getRealmEncryptionKeyPair() != null) tracker.onSyncCycle() }
    }
    // SL-6: *Stop sharing* and its hold (`shared-realm-lifecycle.md` §6.2).
    mergerRegistry.register(RealmStopMerger())
    if (personalRelay != null && realmRegistry.sharedRealmStopper == null) {
        val session = this
        val stopper = SharedRealmStopper(
            executionContext = session,
            cryptoManager = cryptoManager,
            realmRegistry = realmRegistry,
            relay = personalRelay,
            restore = { realmId ->
                SharedRealmGrantManager(
                    session, syncManager, cryptoManager, personalRelay, realmRegistry, grantedRelayFactory, nowMs,
                ).restoreAfterCancel(realmId)
            },
            deleteRealmRowsLocally = { realmId -> realmRegistry.sharedRealmEnder?.deleteRealmContent(realmId) },
            scope = scope,
            nowMs = nowMs,
            takeoverRank = { SharedRealmStopper.ownerDeviceRank(session, syncManager.currentDeviceId) },
        )
        realmRegistry.sharedRealmStopper = stopper
        scheduler.addSyncCycleHook { if (syncManager.getRealmEncryptionKeyPair() != null) stopper.onSyncCycle() }
    }
    val directory = GrantContactDirectory(this)
    val grantPoll = BackgroundGrantPoll(
        grantOps = realmRegistry.grantOps,
        pollsRun = { realmRegistry.grantPollsRun },
        nowMs = nowMs,
        isUnlocked = { syncManager.getRealmEncryptionKeyPair() != null },
        // A wiring without the contact service declares no such relation, and has nobody to poll.
        hasGrantableContact = { runCatching { directory.all().any { it.isGrantable } }.getOrDefault(false) },
        poll = { executeAsync<Data>(operationId = PollPendingGrants.ID, caller = null, params = null) },
        scope = scope,
    )
    scheduler.addSyncCycleHook { grantPoll.onSyncCycle() }
}
