package org.tenshu.sync.proxy.impl

import kotlinx.coroutines.sync.withLock

import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.common.impl.TStringDto
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.db.StoreWipeNotFinished
import org.tenshu.core.common.util.runCatchingCancellable
import org.tenshu.sync.common.SyncManager
import org.tenshu.sync.proxy.DeviceAccessRevocationOutbox
import org.tenshu.sync.proxy.RealmRegistry
import org.tenshu.sync.proxy.pendingTombstoneCount
import org.tenshu.sync.proxy.purgeOutboundQueues
import org.tenshu.sync.RevokeDevice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * `ForgetThisDevice` — discard this device's realm identity (see the op's KDoc for why).
 *
 * ⚠⚠ **The step order is the whole implementation.** Each edge is pinned by a failure that has
 * actually happened on this project:
 *
 * 1. **Retire the row, and wait for the tombstone to leave.** `RevokeDevice` has no self-guard by
 *    design, so a device can retire itself while it still holds the keys to prove it. The push is
 *    signed with the A4 key step 3 deletes, so a tombstone still sitting in `PENDING_TOMBSTONES`
 *    when the key goes can **never** be pushed — and the wipe manufactures the orphaned `Device`
 *    row it exists to prevent.
 * 2. **Purge the outbound queues — between 1 and 3, not after.** Minting an `SessionContext` is
 *    opening a session; doing it once the custody keys are gone silently yields nothing (observed
 *    on iOS 2026-08-19, where the purge reported "not reachable" and never ran).
 * 3. **Purge the custody bucket.**
 *
 * ⚠ A failed retirement never blocks the wipe. People forget a device precisely when something is
 * broken, and a refusal would strand them; the outcome string names the leftover row and the remedy
 * instead of hiding it.
 */
internal class ForgetThisDeviceImplementation(
    private val syncManager: SyncManager,
    /**
     * Builds the real [RevokeDeviceImplementation], not a re-implementation of it. The retire step
     * must stay byte-identical to an ordinary removal — same tombstone, same `revokedDeviceId`,
     * same key revocations — or a device that forgets itself would leave the realm in a subtly
     * different state from one removed by a peer.
     *
     * ⚠ A **factory** rather than an instance so each run can bind its own strip-failure observer;
     * the instance it returns is still the ordinary one.
     */
    private val revokeDevice: (onRelayStripFailed: () -> Unit) -> AsyncOperationImplementation,
    private val nowMs: () -> Long,
    /**
     * The shared realms this device runs, each a [org.tenshu.sync.proxy.RealmRuntime] holding its
     * own copy of this device's id and A4 pair (or a per-realm key) and its own pull cursor.
     * `null` where shared realms are not wired.
     */
    private val realmRegistry: RealmRegistry? = null,
    /**
     * Whether the relay is refusing this device's identity right now
     * (`SyncScheduler.relayRefusesThisDevice`). Polled by the retirement wait; see its short-circuit.
     * `{ false }` where no scheduler is reachable, which keeps the bounded wait as the only exit.
     */
    private val relayRefusesThisDevice: () -> Boolean = { false },
    /**
     * Runs its block with no sync cycle in flight (`SyncScheduler.whileQuiet`). Runs it as it is
     * where no scheduler is reachable: then there is no cycle to keep out. ⚠ No default: a wiring
     * that forgot it would wipe the store under a running cycle, and look right.
     */
    private val whileSyncIsQuiet: suspend (suspend () -> Data) -> Data,
    /**
     * Drops the saves and content held in memory while the realm was locked, returning how many
     * (`SyncScheduler.discardHeldWork`). `{ 0 }` where no scheduler is reachable. ⚠ No default: a
     * wiring that forgot it would replay the wiped store's held saves into the next realm paired.
     */
    private val discardHeldWork: () -> Int,
) : AsyncOperationImplementation {

    override suspend fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        // ⚠⚠ No shared realm may register for the whole forget, and none survives it — see
        // [RealmRegistry.whileForgetting]. Step 2b below stops the ones already running.
        val registry = realmRegistry ?: return forget(sessionContext, implementationFactory)
        // ⚠ And no grant operation runs across it: an accept or rotation in flight (its emitter drain can take 30 s)
        // would save a membership after the wipe, which the join observer re-registers under the new identity.
        return registry.grantOps.withLock { registry.whileForgetting { forget(sessionContext, implementationFactory) } }
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun <T : Data?> forget(
        sessionContext: SessionContext,
        implementationFactory: OperationImplementationFactory,
    ): T {
        // 1 — leave the realm before destroying the means to say so.
        val retirement = runCatchingCancellable { retireThisDeviceRow(sessionContext, implementationFactory) }
            .getOrElse { LEFTOVER_ROW }

        // ⚠⚠ From here to the new identity no sync cycle runs (`SyncScheduler.whileQuiet`): one that ran
        // across the wipe would judge a store whose folders are gone and delete their files realm-wide.
        // After the retirement, which needs the cycles to push it.
        // ⚠⚠ And it is not cancellable once the row is retired: stopped half-way, cycles would resume on
        // an emptied store under the identity being discarded.
        return withContext(NonCancellable) {
            whileSyncIsQuiet { discard(sessionContext, retirement) as Data } as T
        }
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun <T : Data?> discard(sessionContext: SessionContext, retirement: String): T {
        // Read now: the new identity has none, and the second purge below needs the realm being left.
        val leavingOwnerId = syncManager.residentOwnerId
        // 2 — drop what this device staged to send; it is addressed to a realm it is leaving.
        // ⚠ The realm being left, so the owner-scoped rekey retry journal is cleared too.
        val queued = runCatching {
            sessionContext.purgeOutboundQueues(leavingOwnerId)
        }.getOrNull()

        // 2b — stop every shared realm. ⚠⚠ Each runtime holds its own copy of the identity being
        // forgotten and its own in-memory cursor: left registered, the scheduler goes on pushing
        // under the old id and key and pulls the realm straight back into the store wiped below
        // (§7i.5). Before the wipe, so nothing refills it; the next membership to sync in
        // registers afresh under the new identity.
        val sharedRealmsStopped = realmRegistry?.unregisterAll() ?: 0
        if (sharedRealmsStopped > 0) println("forgetThisDevice -> $sharedRealmsStopped shared realm(s) stopped")

        // 3 — the local copy of realm data (RG-3 / D3, decided 2026-08-23).
        //
        // ⚠⚠ BEFORE the custody purge, and the order is the whole point. Custody-gone-store-present
        // is the exact half-state D3 forbids: a fresh device id registered with no realm, `401` on
        // every push, and an app that still looks signed in to the realm it just left. The reverse —
        // store gone, custody briefly alive — is recoverable, because a device that still holds its
        // identity simply re-syncs. So if this sequence is interrupted, fail toward the recoverable
        // half.
        //
        // ⚠⚠ A wipe that STARTED and did not finish (`StoreWipeNotFinished`, the iOS shared store on
        // SQLite) is a third outcome, never folded into "not dropped" (`ios-shared-store-sqlite.md`
        // §13's rule): the store is still present behind its wipe marker, so step 4 does not run and
        // custody stays. The user repeats the forget, which completes over the finished or
        // still-marked store. A plain try, not `runCatching(...).getOrDefault`, so the type test is
        // on the caught exception itself.
        var notFinished: StoreWipeNotFinished? = null
        val storeDropped = try {
            syncManager.wipeLocalStore()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (unfinished: StoreWipeNotFinished) {
            notFinished = unfinished
            false
        } catch (failure: Throwable) {
            false
        }
        val queueNote = queued?.let { "$it queued item(s) dropped" } ?: "queues not reachable"
        if (notFinished != null) {
            println("forgetThisDevice -> the store's wipe did not finish (${notFinished.message}); custody kept")
            return TStringDto("⚠ not finished — $retirement; $queueNote; the local store's wipe did not finish, try again") as T
        }

        // 3b — what was held in memory while the realm was locked is the wiped store's. ⚠⚠ Left, the
        // next unlock edge replays it into whichever realm is paired next, another person's included.
        // Before the identity, so no edge can come between; saves made from here on are the new store's.
        val heldDropped = runCatching(discardHeldWork).getOrElse {
            println("forgetThisDevice -> the work held for the unlock edge could not be dropped: $it")
            0
        }
        if (heldDropped > 0) println("forgetThisDevice -> $heldDropped held save(s) and content emit(s) dropped")

        // 4 — the identity itself (its cursor reset tolerates a fenced handle, B.14 (192)).
        // ⚠ Reported, never assumed. `WipeableObjectStore` is an optional capability, so a store that
        // cannot wipe says so here rather than leaving a silent half reset behind.
        val storeNote = if (storeDropped) "local store dropped" else "⚠ local store NOT dropped"

        // ⚠⚠ Reports a clean forget only once the NEW key is at rest (threat model A4, *lifecycle*):
        // a key held in memory alone would be paired, then replaced by a restart, orphaning the
        // admitted id at the relay. ⚠ Not "not finished": custody is already gone, so a repeated
        // forget would NOT report a leftover row — the row and the store are reported beside it.
        val keyNote = try {
            syncManager.forgetThisDevice()
            null
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            println("forgetThisDevice -> the new device key could not be saved: $failure")
            "⚠ $NEW_KEY_NOT_SAVED"
        }
        // ⚠⚠ Again, now that nothing can be sealed under the old identity: an app that saved or deleted
        // something after the first purge queued it for the realm just left, and pairing back into that
        // realm would send it.
        runCatching { sessionContext.purgeOutboundQueues(leavingOwnerId) }
        val tail = listOfNotNull(storeNote, keyNote).joinToString("; ")
        return TStringDto("forgotten — $retirement; $queueNote; $tail") as T
    }

    private suspend fun retireThisDeviceRow(
        sessionContext: SessionContext,
        factory: OperationImplementationFactory,
    ): String {
        val deviceId = syncManager.currentRealmContext()?.deviceId ?: return "no realm to leave"

        // ⚠ Set from inside the revocation when the relay refuses the admission strip — see the
        // short-circuit below for what it is used for, and what it deliberately is not.
        var relayStripFailed = false
        val revoked = runCatchingCancellable {
            revokeDevice { relayStripFailed = true }.execute<Data?>(
                sessionContext = sessionContext,
                operationContext = null,
                implementationFactory = factory,
                caller = null,
                params = mapOf(
                    RevokeDevice.Params.DEVICE_ID to TStringDto(deviceId),
                ),
            )
        }
        if (revoked.isFailure) return LEFTOVER_ROW

        // ⚠⚠ **Do not wait out the timeout when the relay just refused us.** The strip and the
        // tombstone push are different endpoints on the *same* relay, and the things that break one
        // — the realm gone, no network, broken auth — break the other. Waiting the full
        // [RETIREMENT_PUSH_TIMEOUT_MS] there buys nothing and costs every second of it, in front of
        // a user who has already committed to an irreversible action and is watching a spinner.
        //
        // Measured 2026-08-26: a relay answering `404 Realm not found` made this the *common* path,
        // not an edge — the poll ran its full 8s on every attempt, which is most of the ~10s wait
        // that got reported as "confirming does nothing".
        //
        // ⚠⚠ It reports [UNCONFIRMED], never [LEFTOVER_ROW]. This is a **pessimistic short-circuit,
        // not a diagnosis**: a strip failure makes a successful push unlikely, not impossible, so
        // claiming the row is definitely still there would send the user off to fix something that
        // may not be broken. Say what is true — we stopped waiting and do not know.
        //
        // ⚠⚠ And it deliberately does NOT look at *why* the strip failed. The relay reports it as a
        // message string with no structured status, and matching relay errors by their text is a
        // trap this project has already been caught by (`docs/tech-debt.md`: an H2 connection makes
        // the reason phrase empty, so the match is inert in production and green everywhere else).
        // Any failure is treated the same, which needs no parsing to stay correct.
        if (relayStripFailed) return UNCONFIRMED

        // ⚠⚠ "Actually left" is directly observable: `SyncScheduler` drains PENDING_TOMBSTONES and
        // removes what it pushed, so an empty array is the honest signal. Bounded — a device with no
        // connectivity must still be able to forget itself.
        //
        // ⚠⚠ The second short-circuit, for the device the strip cannot speak for: a **joiner** holds
        // no A1, so `RevokeDevice` never tries the strip and [relayStripFailed] stays false even when
        // the relay has stopped accepting this device (already removed by its owner, or forgotten by
        // the relay). Its tombstone push is then refused on every attempt, and the wait used to run
        // all [RETIREMENT_PUSH_TIMEOUT_MS] for it. The scheduler knows: a `401` it cannot repair holds
        // [relayRefusesThisDevice]. Checked on every poll, after the queue, because the scheduler may
        // meet that `401` while we wait, and because a queue that already emptied is a confirmed
        // removal whatever the relay says afterwards. [UNCONFIRMED] for the reason the strip branch
        // gives: we stopped waiting, and cannot tell "the owner already retired this row" from "the
        // relay forgot us and the row is still there".
        // ⭐ §5b R2a: and the signed self-removal (`/sync/device-access/revoke`) too, which the
        // scheduler drains just before the tombstones. Same bound: the wipe never waits longer.
        val accessRevocations = DeviceAccessRevocationOutbox(sessionContext)
        val deadline = nowMs() + RETIREMENT_PUSH_TIMEOUT_MS
        while (nowMs() < deadline) {
            if (sessionContext.pendingTombstoneCount() == 0 && accessRevocations.count() == 0) {
                // ⚠ Nothing owed is not the same as applied: the relay may have refused this device's own removal.
                val self = syncManager.currentDeviceId
                if (self.isNotEmpty() && accessRevocations.notApplied(self)) return SELF_REMOVAL_REFUSED
                return "removed from your realm"
            }
            if (relayRefusesThisDevice()) return UNCONFIRMED
            delay(RETIREMENT_POLL_MS)
        }
        // ⚠⚠ Only THIS device's own leaving is what [LEFTOVER_ROW] claims. When that went and what is still owed is
        // the removal of ANOTHER device, saying "this device is still listed" is false — and the true news is
        // worse: the purge below drops that signed request, so the other device's relay access may stay open.
        val self = syncManager.currentDeviceId
        val selfOwed = self.isNotEmpty() && accessRevocations.pending().any { it.deviceId == self }
        if (sessionContext.pendingTombstoneCount() == 0 && !selfOwed) return OTHER_REMOVAL_UNCONFIRMED
        return LEFTOVER_ROW
    }

    // ⚠⚠ Every outcome that is not a clean removal contains "⚠" — the web's `Session.clear` reads
    // exactly that to tell the user "could not confirm" (`tenshu-sdk-js` `Session.kt` `purgeRealm`).
    // A new warning outcome must keep the mark, or a browser will report a removal that did not happen.
    private companion object {
        /** Long enough for a wake + one relay round trip; short enough that an offline device is
         *  not held hostage, which is the state a user forgetting a device is most likely in. */
        const val RETIREMENT_PUSH_TIMEOUT_MS = 8_000L
        const val RETIREMENT_POLL_MS = 150L

        /** ⚠ An *announced* outcome with a named remedy — never a silent orphan. */
        const val LEFTOVER_ROW =
            "⚠ this device is still listed in your realm — remove it from another device"

        /**
         * ⚠ Distinct from [LEFTOVER_ROW] on purpose. We stopped waiting early because the relay
         * refused us, so we never learned whether the tombstone landed — asserting the row is still
         * there would send the user to fix something that may already be fine.
         */
        /** ⚠ Its phrase is matched by Control's Welcome notice (`FORGET_OUTCOME_KEY_NOT_SAVED`). */
        const val NEW_KEY_NOT_SAVED =
            "new device key NOT saved — quit and reopen Tenshu Control before pairing"

        /** This device left, but a removal of another device it signed never reached the relay before the wipe. */
        const val OTHER_REMOVAL_UNCONFIRMED =
            "⚠ a device you removed earlier may still connect — sign in on another device and check Removed devices"

        /** The relay refused this device's own removal (`refused`/`superseded`): its access may still be open. */
        const val SELF_REMOVAL_REFUSED =
            "⚠ the relay did not apply this device's removal — remove it from another device"

        const val UNCONFIRMED =
            "⚠ could not confirm this device left your realm — check your devices from another one"
    }
}
