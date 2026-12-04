package org.tenshu.sync.proxy

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import org.tenshu.core.Data
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.relation.relationReference
import org.tenshu.core.common.security.ownerIdForMasterPublicKey
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.placement.Placement
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.identity.AwaitedAcceptance
import org.tenshu.identity.Entitlement
import org.tenshu.identity.EntitlementSignature
import org.tenshu.identity.GrantedMembership
import org.tenshu.identity.IdentityService
import org.tenshu.identity.OwnedRealmMaster
import org.tenshu.identity.RealmReclaim
import org.tenshu.identity.RealmRewrap
import org.tenshu.identity.RealmStop
import org.tenshu.identity.ReceivedLeave
import org.tenshu.identity.RetainedRealmKey
import org.tenshu.identity.SharedRealmMembership
import org.tenshu.sync.common.RealmDeletion
import org.tenshu.sync.common.RealmDeletionCancel
import org.tenshu.sync.common.RealmStopAnswer
import org.tenshu.sync.common.RealmStopCancelAnswer
import org.tenshu.sync.common.SemanticMerger
import org.tenshu.sync.common.ShareRecordEvidence
import org.tenshu.sync.common.SyncRelay
import org.tenshu.core.common.entitlement.StorageTiers

/**
 * *Stop sharing* on the owner's devices (`shared-realm-lifecycle.md` §6.2), and everything the 7-day hold asks of them.
 *
 * - [stop] signs a [RealmDeletion] with the realm master and posts it. Access ends at the relay at once. Every owner
 *   device then keeps the realm's custody rows **inert** ([isStopped]): the master key cannot be derived again, and a
 *   cancel needs it.
 * - [undo] signs the [RealmDeletionCancel] for that exact deletion. Offline it stays queued ([RealmStop.State.CANCELLING]).
 *   Once the relay confirms, every earlier member is revoked and the key rotated **before** the realm takes a write
 *   ([RealmStop.State.RESTORING]), so nobody who had access gets it back without a new invitation.
 * - [onSyncCycle] asks the relay about each owned realm once per session and once a day, and whenever a write is
 *   refused `402 realm_stopped`, so a device learns of a stop another one made. Once the relay says the realm is
 *   erased, the custody rows go with tombstones and the allowance is released at commerce.
 *
 * ⚠⚠ The relay's answer is checked here: a stop record must verify under the realm's own master key, so a relay can
 * withhold one but never invent one. A relay that lies "cancelled" only makes this device try a write that is refused.
 *
 * ⚠⚠ Every step runs under the grant lock and beside the sync tick, never inside it, as the rest of the grant code does.
 */
internal class SharedRealmStopper(
    private val executionContext: ExecutionContext,
    private val cryptoManager: SyncCryptoManager,
    private val realmRegistry: RealmRegistry,
    private val relay: SyncRelay,
    /** Re-registers a cancelled realm, revokes everyone it had and rotates its key ([SharedRealmGrantManager.restoreAfterCancel]). */
    private val restore: suspend (realmId: String) -> Unit,
    /** Deletes a realm's own rows and bytes from this device as ingest would, emitting nothing ([SharedRealmEnder]). */
    private val deleteRealmRowsLocally: (realmId: String) -> Unit,
    private val scope: CoroutineScope,
    private val nowMs: () -> Long,
    private val checkIntervalMs: Long = CHECK_INTERVAL_MS,
    private val undoTakeoverGraceMs: Long = UNDO_TAKEOVER_GRACE_MS,
    /**
     * This device's place among the account's devices (`0` = first by device id, [ownerDeviceRank]). ⚠⚠ A stuck undo step
     * is taken over after `(1 + rank)` graces (review of finding 2): two devices crossing one grace together would both
     * restore and fork the key; staggered, the second's pull brings the first's finished undo. A dead first device is
     * covered by the next one a grace later.
     */
    private val takeoverRank: () -> Int = { 0 },
) {
    private val lock = reentrantLock()
    private val nextCheckAt = HashMap<String, Long>()
    private val askNow = mutableSetOf<String>()

    /**
     * Erased realms whose rows this device deleted in this process. ⚠⚠ Every owner device deletes its own copy, and the
     * synced row may reach a device already `released` (another device saw the erasure and commerce confirmed), or
     * `erased` with the master already tombstoned (Codex): neither is otherwise a step left to take. So each erased stop
     * runs [finishErased] once per process, which is idempotent and cheap once the copy is gone.
     */
    private val cleanedHere = mutableSetOf<String>()
    private var running: Job? = null

    /**
     * ⚠⚠ The undo steps this device owns, in this process (share lifecycle's final review, finding 2). A `cancelling` or
     * `restoring` row is synced, so every owner device sees it, and it may arrive before the rotation rows of the device
     * that is restoring. A second device that took it for its own step would revoke and rotate again from the same key:
     * the key forks, and an invitee is left on a dead key or revoked. So only the device that chose *Undo* sends the
     * cancel, only the one whose cancel lifted the hold ([RealmStopCancelAnswer.CANCELLED]) restores, and any other
     * device takes a step over only once the step stood still ([undoTakeoverGraceMs], then a complete personal pull
     * begun after it): the device that owned it crashed, or lost the relay's reply. In memory, so a restart makes this
     * device's own step a takeover too, finished after the same wait.
     */
    private val ownUndo = HashMap<String, OwnUndo>()

    /** Another device's undo step this device has seen, and since when ([mayTakeUndoStep]). */
    private val foreignUndo = HashMap<String, ForeignUndo>()

    private class OwnUndo(
        val deletedAt: Long,
        val state: String,
        /** Taken over after the wait: an `already cancelled` answer then means nobody restored, not someone else. */
        val takenOver: Boolean,
        /** When this device took the step. No other device can take it over before this plus the grace. */
        val since: Long,
        /** Restoring only: the personal pull count when the relay confirmed. The restore waits for a complete one. */
        val pullMark: Long = Long.MIN_VALUE,
    )

    private class ForeignUndo(val deletedAt: Long, val state: String, val seenAt: Long, var pullMark: Long? = null)

    /** Whether [realmId] is one this account stopped sharing and has not restored. Costs one read. */
    fun isStopped(realmId: String): Boolean {
        val row = stopRow(realmId) ?: return false
        return RealmStop.State.isInert(row.state.get())
    }

    /** Whether owner operations other than the restore itself must refuse [realmId]. */
    fun blocksOwnerOps(realmId: String): Boolean {
        val state = stopRow(realmId)?.state?.get() ?: return false
        return RealmStop.State.isInert(state) && state != RealmStop.State.RESTORING
    }

    /** A write into [realmId] came back `402 realm_stopped`: ask the relay on the next cycle. */
    fun onRefusedAsStopped(realmId: String) {
        lock.withLock { askNow += realmId }
    }

    /**
     * Stop sharing [realmId]. ⚠ Call holding the grant lock.
     *
     * @throws SharedRealmGrantException when this device is not the owner, the relay cannot be reached, or the relay
     *   holds no evidence that this realm was ever shared.
     */
    suspend fun stop(realmId: String, revokeOutstandingGrants: suspend () -> Boolean) {
        val master = ownedMaster(realmId)
            ?: throw SharedRealmGrantException("only the owner can stop sharing this folder")
        val existing = stopRow(realmId)
        if (existing != null && RealmStop.State.isInert(existing.state.get())) return
        // ⚠⚠ After a cancel the relay refuses any deletion at or before the cancelled one, so a new stop is later. And a
        // member ends only on a deletion newer than its own capability (§5.1 rule 4): an owner device whose clock is
        // behind the one that granted would otherwise sign a stop every member ignores.
        val newestGrant = runCatching {
            MembershipRecords(executionContext, cryptoManager).members(realmId).values.maxOfOrNull { it.issuedAt }
        }.getOrNull() ?: 0L
        var deletedAt = maxOf(nowMs(), (existing?.deletedAt?.toEpochMilliseconds() ?: 0L) + 1, newestGrant + 1)
        var revokedGrants = false
        repeat(3) {
            val deletion = sign(realmId, deletedAt, master)
            when (val answer = relay.stopSharedRealm(deletion, shareRecord(realmId))) {
                is RealmStopAnswer.Holding -> {
                    deactivate(realmId)
                    if (answer.deletedAt != deletedAt) {
                        // ⚠⚠ The relay already holds another owner device's stop and kept it: a cancel must quote that
                        // one. Its signed record comes from `standing`, verified like any other.
                        lock.withLock { askNow += realmId }
                        checkOne(realmId)
                        return
                    }
                    saveStop(realmId, deletedAt, deletion.signature, answer.erasesAt, RealmStop.State.HOLDING)
                    lock.withLock { nextCheckAt[realmId] = maxOf(answer.erasesAt, nowMs() + AFTER_HOLD_RECHECK_MS) }
                    // Best effort: commerce keeps the mark and posts it again from its own sweep (§8.2).
                    runCatchingCancellableUnit { release(realmId, deletion, master.publicKey) }
                    return
                }
                is RealmStopAnswer.Erased -> {
                    if (answer.deletedAt != deletedAt) {
                        checkOne(realmId)
                        return
                    }
                    saveStop(realmId, deletedAt, deletion.signature, 0L, RealmStop.State.ERASED)
                    finishErased(realmId)
                    return
                }
                is RealmStopAnswer.Cancelled -> {
                    // Our clock is behind the cancel another owner device stamped: sign one past it.
                    deletedAt = maxOf(nowMs(), (answer.cancelledThrough ?: deletedAt) + 1)
                }
                RealmStopAnswer.NotAShare -> {
                    // ⚠ A share nobody accepted yet has no member history, but its invitees hold the key. Revoking
                    // their waiting keys ends that exposure and is the evidence the relay asks for.
                    if (revokedGrants || !revokeOutstandingGrants()) {
                        throw SharedRealmGrantException("the relay has no record that this folder was shared")
                    }
                    revokedGrants = true
                }
                RealmStopAnswer.Failed ->
                    throw SharedRealmGrantException("could not reach the relay to stop sharing — try again when online")
            }
        }
        throw SharedRealmGrantException("the relay did not accept the stop — try again")
    }

    /**
     * Undo the stop of [realmId] during its hold. ⚠ Call holding the grant lock. Offline, the request stays queued and
     * this returns; the folder stays stopped until the relay confirms.
     */
    suspend fun undo(realmId: String) {
        val row = stopRow(realmId) ?: throw SharedRealmGrantException("this folder was not stopped")
        when (row.state.get()) {
            RealmStop.State.CANCELLED -> return
            RealmStop.State.ERASED, RealmStop.State.RELEASED ->
                throw SharedRealmGrantException("the hold has ended and the folder was erased")
            // ⚠⚠ Another device's undo in flight is not this one's to repeat (finding 2): it finishes there, or is taken
            // over here once it stood still.
            RealmStop.State.RESTORING, RealmStop.State.CANCELLING -> {
                if (!mayTakeUndoStep(realmId, row)) return
                if (row.state.get() == RealmStop.State.RESTORING) finishRestore(realmId) else sendCancel(realmId)
                return
            }
        }
        lock.withLock {
            ownUndo[realmId] = OwnUndo(row.deletedAt.toEpochMilliseconds(), RealmStop.State.CANCELLING, takenOver = false, since = nowMs())
        }
        saveStop(realmId, row, RealmStop.State.CANCELLING)
        sendCancel(realmId)
    }

    /** Called on every tick. Launches at most one pass, beside the tick. */
    fun onSyncCycle() {
        if (realmRegistry.isForgetting || realmRegistry.grantOps.isLocked) return
        if (running?.isActive == true) return
        deactivateSyncedStops()
        val now = nowMs()
        val due = ownedRealms().filter { realmId -> isDue(realmId, now) } + pendingRows()
        if (due.isEmpty()) return
        running = scope.launch {
            try {
                realmRegistry.grantOps.withLock { due.distinct().forEach { checkOne(it) } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                println("SharedRealmStopper -> pass failed (next cycle retries): ${e.message}")
            }
        }
    }

    /** One realm's step. ⚠ Holding the grant lock. Exposed for tests. */
    suspend fun checkOne(realmId: String) {
        val now = nowMs()
        lock.withLock {
            askNow -= realmId
            nextCheckAt[realmId] = now + checkIntervalMs
        }
        val row = stopRow(realmId)
        // ⚠ Past its hold a stop is asked about again soon, not a day later: the custody rows, the master key among
        // them, and the reserved allowance last until this device hears of the erasure.
        if (row?.state?.get() == RealmStop.State.HOLDING) {
            val nextAfterHold = maxOf(row.erasesAt.toEpochMilliseconds(), now + AFTER_HOLD_RECHECK_MS)
            lock.withLock { nextCheckAt[realmId] = minOf(now + checkIntervalMs, nextAfterHold) }
        }
        when (row?.state?.get()) {
            RealmStop.State.CANCELLING -> {
                if (mayTakeUndoStep(realmId, row)) sendCancel(realmId)
                return
            }
            RealmStop.State.RESTORING -> {
                if (mayTakeUndoStep(realmId, row)) finishRestore(realmId)
                return
            }
            RealmStop.State.ERASED -> {
                finishErased(realmId)
                return
            }
            RealmStop.State.RELEASED -> {
                finishErased(realmId)
                return
            }
        }
        val master = ownedMaster(realmId) ?: return
        val standing = relay.realmStanding(realmId, memberAuthorityPublicKey = null, masterPublicKey = master.publicKey)
            ?: return
        val deletion = standing.verifiedDeletion(realmId, cryptoManager::verifyEd25519, ::ownerIdForMasterPublicKey)
        if (deletion == null) {
            // ⚠⚠ Erased with no stop of its own: an owner's account closed and the relay erased the share on the master
            // proof commerce held (§7.2, finding 6). Left alone, this device keeps the custody rows, shows the share as
            // live and retries its writes for good.
            if (standing.realmErased && row?.state?.get().let { it == null || it == RealmStop.State.CANCELLED }) {
                endErasedByClosure(realmId, row)
            }
            // Otherwise a cancel another owner device made: its row normally syncs here first. ⚠ Nothing is restored on
            // the relay's word alone; a relay can only withhold a stop, and this device then simply carries on.
            return
        }
        // A stop this device already knows of, or one no newer than a stop it cancelled: nothing new. ⚠⚠ A relay that
        // re-serves a cancelled deletion must never bring back the hold, let alone the erasure below.
        if (row != null) {
            val known = row.deletedAt.toEpochMilliseconds()
            if (known > deletion.deletedAt) return
            if (known == deletion.deletedAt && row.state.get() == RealmStop.State.CANCELLED) return
        }
        if (standing.erased) {
            // ⚠⚠ `erased` is an unsigned flag. Before this device deletes its copy and tombstones the custody rows, it
            // posts the signed deletion itself: only an `erased` answer to that, the idempotent stop route's own, counts.
            val confirmed = relay.stopSharedRealm(deletion, shareRecord = null)
            if (confirmed !is RealmStopAnswer.Erased || confirmed.deletedAt != deletion.deletedAt) return
            saveStop(realmId, deletion.deletedAt, deletion.signature, standing.erasesAt ?: 0L, RealmStop.State.ERASED)
            finishErased(realmId)
            return
        }
        // ⚠⚠ A held stop is posted again: only a re-post makes the relay run its member-device purge again. The first
        // post may have recorded the hold and then failed mid-purge with a 5xx, before the stop could hand commerce its
        // release mark, and then nothing else would retry. Idempotent: the relay's first hold stands. Until the relay
        // answers this very hold, ask again on the short cadence rather than the daily one.
        val repost = relay.stopSharedRealm(deletion, shareRecord = null)
        if (repost is RealmStopAnswer.Erased && repost.deletedAt == deletion.deletedAt) {
            // The stop route's own `erased` for this very deletion: a closure erased the realm during the hold (§6.4's rule).
            saveStop(realmId, deletion.deletedAt, deletion.signature, standing.erasesAt ?: 0L, RealmStop.State.ERASED)
            finishErased(realmId)
            return
        }
        if (repost !is RealmStopAnswer.Holding || repost.deletedAt != deletion.deletedAt) {
            lock.withLock { nextCheckAt[realmId] = minOf(nextCheckAt[realmId] ?: Long.MAX_VALUE, now + AFTER_HOLD_RECHECK_MS) }
        }
        if (row != null && row.deletedAt.toEpochMilliseconds() == deletion.deletedAt && row.state.get() != RealmStop.State.CANCELLED) {
            // The row may have synced from the owner device that stopped while this one's runtime was up.
            deactivate(realmId)
            return
        }
        saveStop(realmId, deletion.deletedAt, deletion.signature, standing.erasesAt ?: 0L, RealmStop.State.HOLDING)
        deactivate(realmId)
        // As after a stop of our own: commerce keeps the mark and its sweep re-posts the stop every pass (§8.2).
        runCatchingCancellableUnit { release(realmId, deletion, master.publicKey) }
    }

    private suspend fun sendCancel(realmId: String) {
        val row = stopRow(realmId) ?: return
        val master = ownedMaster(realmId) ?: return
        val deletedAt = row.deletedAt.toEpochMilliseconds()
        val cancel = RealmDeletionCancel(
            realmId, deletedAt,
            cryptoManager.signEd25519(master.privateKey, RealmDeletionCancel.message(realmId, deletedAt)),
        )
        val own = lock.withLock { ownUndo[realmId]?.takeIf { it.deletedAt == deletedAt } }
        when (val answer = relay.cancelSharedRealmStop(cancel)) {
            // ⚠⚠ The restore is this device's only if its own cancel lifted the hold, or it took the step over after the
            // wait and still finds nobody restoring. A fresh step of its own restores at once: no other device can take a
            // step over before it stood still for the grace. Any other waits for a complete personal pull begun now, so a
            // device that took over meanwhile has synced its restore and this one finds the row past `restoring`.
            RealmStopCancelAnswer.CANCELLED, RealmStopCancelAnswer.ALREADY_CANCELLED -> {
                if (answer == RealmStopCancelAnswer.ALREADY_CANCELLED && own?.takenOver != true) {
                    // An earlier cancel lifted it: another owner device's, which restores, or one of ours whose reply was
                    // lost, which the takeover finishes.
                    lock.withLock { ownUndo.remove(realmId) }
                    return
                }
                val fresh = answer == RealmStopCancelAnswer.CANCELLED && own != null && !own.takenOver &&
                    nowMs() < own.since + undoTakeoverGraceMs
                lock.withLock {
                    ownUndo[realmId] = OwnUndo(
                        deletedAt, RealmStop.State.RESTORING, takenOver = own?.takenOver == true, since = nowMs(),
                        pullMark = if (fresh) Long.MIN_VALUE else realmRegistry.personalPulls.observe(),
                    )
                }
                saveStop(realmId, row, RealmStop.State.RESTORING)
                if (fresh) finishRestore(realmId)
            }
            RealmStopCancelAnswer.ERASED -> {
                lock.withLock { ownUndo.remove(realmId) }
                // ⚠⚠ The cancel route's `410` is unsigned, like `standing`'s flag (§6.4, finding 10): only the stop route's
                // `erased` for this row's own signed deletion deletes the copy and the custody. Otherwise the hold stands
                // and the next cycle asks again.
                val deletion = RealmDeletion(realmId, deletedAt, row.signature.get())
                val confirmed = relay.stopSharedRealm(deletion, shareRecord = null)
                if (confirmed !is RealmStopAnswer.Erased || confirmed.deletedAt != deletedAt) {
                    saveStop(realmId, row, RealmStop.State.HOLDING)
                    lock.withLock { askNow += realmId }
                    return
                }
                saveStop(realmId, row, RealmStop.State.ERASED)
                finishErased(realmId)
                throw SharedRealmGrantException("the hold has ended and the folder was erased")
            }
            // ⚠ Not "restored": the relay may hold a newer stop than this row names. Ask it on the next cycle.
            RealmStopCancelAnswer.NO_SUCH_STOP -> {
                saveStop(realmId, row, RealmStop.State.HOLDING)
                lock.withLock { askNow += realmId }
            }
            RealmStopCancelAnswer.FAILED -> Unit
        }
    }

    /**
     * ⚠⚠ The realm is still inert while [RealmStop.State.RESTORING]: [restore] re-registers it, revokes every earlier
     * member and rotates the key, and only then is it [RealmStop.State.CANCELLED]. A crash in between resumes here.
     */
    private suspend fun finishRestore(realmId: String) {
        restore(realmId)
        val row = stopRow(realmId) ?: return
        if (row.state.get() == RealmStop.State.RESTORING) saveStop(realmId, row, RealmStop.State.CANCELLED)
        lock.withLock { ownUndo.remove(realmId) }
    }

    /**
     * Whether this device takes [row]'s undo step now ([ownUndo]). ⚠ Its own `cancelling` at once; its own `restoring`
     * after a complete personal pull begun at the confirmation; another device's step only after
     * [undoTakeoverGraceMs] and then a complete personal pull begun after that wait, with the row unchanged throughout.
     */
    private fun mayTakeUndoStep(realmId: String, row: RealmStop): Boolean {
        lock.withLock { return mayTakeUndoStepLocked(realmId, row) }
    }

    private fun mayTakeUndoStepLocked(realmId: String, row: RealmStop): Boolean {
        val deletedAt = row.deletedAt.toEpochMilliseconds()
        val state = row.state.get()
        ownUndo[realmId]?.takeIf { it.deletedAt == deletedAt && it.state == state }?.let { own ->
            return realmRegistry.personalPulls.completeSince(own.pullMark)
        }
        val now = nowMs()
        val seen = foreignUndo[realmId]?.takeIf { it.deletedAt == deletedAt && it.state == state }
            ?: ForeignUndo(deletedAt, state, now).also { foreignUndo[realmId] = it }
        val rank = runCatching { takeoverRank() }.getOrDefault(0).coerceIn(0, MAX_TAKEOVER_RANK)
        if (now < seen.seenAt + undoTakeoverGraceMs * (1 + rank)) return false
        val mark = seen.pullMark
        if (mark == null) {
            seen.pullMark = realmRegistry.personalPulls.observe()
            return false
        }
        if (!realmRegistry.personalPulls.completeSince(mark)) return false
        foreignUndo.remove(realmId)
        ownUndo[realmId] = OwnUndo(deletedAt, state, takenOver = true, since = now)
        return true
    }

    /**
     * The relay erased the realm: release the allowance, then delete the custody rows **with** tombstones, so the
     * owner's other devices delete their copy of the master key too. Nothing needs the key any more: the erasure is
     * final, the relay refuses to re-create the realm, and the release reuses the record already signed.
     */
    private suspend fun finishErased(realmId: String) {
        val row = stopRow(realmId) ?: return
        val master = ownedMaster(realmId)
        var released = row.state.get() == RealmStop.State.RELEASED
        if (!released && master != null) {
            val deletion = RealmDeletion(realmId, row.deletedAt.toEpochMilliseconds(), row.signature.get())
            released = runCatching { release(realmId, deletion, master.publicKey) }.getOrDefault(false)
            if (released) saveStop(realmId, row, RealmStop.State.RELEASED)
        }
        deactivate(realmId)
        runCatching { deleteRealmRowsLocally(realmId) }
            .onSuccess { lock.withLock { cleanedHere += realmId } }
            .onFailure { println("SharedRealmStopper -> could not delete $realmId's rows here: ${it.message}") }
        // ⚠⚠ The release names the master PUBLIC key, which nothing else holds, so `OwnedRealmMaster` stays until
        // commerce confirms (retried on the post-hold cadence). Never for good: a device with no commerce client
        // has nobody to ask, and the commerce sweep finishes a release it was handed at the stop.
        val canStillRelease = realmRegistry.sharedRealmEntitlements?.canRelease == true
        deleteCustody(realmId, keepMaster = !released && canStillRelease)
        if (!released && canStillRelease) {
            lock.withLock { nextCheckAt[realmId] = nowMs() + AFTER_HOLD_RECHECK_MS }
        }
    }

    /**
     * The relay says [realmId] is erased and holds no stop of ours (finding 6): an owner's closure erased the share on its
     * master proof, while this device's personal realm lives on. It ends here as a stop's erasure does once released: a
     * [RealmStop] saved `released` (synced, so every owner device ends its copy too), then [finishErased], which deletes the
     * copy and the custody rows. Commerce released the realm itself when the relay reported the erasure, so nothing is asked.
     *
     * ⚠⚠⚠ **Nothing is signed.** A deletion signed here would go to commerce's release, which forwards it to the relay
     * when the realm is not released: on a relay that lied, a genuine master-signed stop, newer than every member's
     * capability, that `standing` would then serve to members, who delete their copies on it (R6). The row carries no
     * signature, which nothing reads on a `released` row.
     *
     * ⚠⚠ On the relay's unsigned `realmErased`, which `standing` gives only to a caller naming the master key, against the
     * erasure record the relay keeps for good. A relay that lies here ends the share on the owner's devices, which a hostile
     * relay can do anyway by erasing what it holds: the owner's personal folder is the source (R1), and members never act
     * on it. Never over a stop in flight: only with no stop row, or a cancelled one.
     */
    private suspend fun endErasedByClosure(realmId: String, row: RealmStop?) {
        val deletedAt = maxOf(nowMs(), (row?.deletedAt?.toEpochMilliseconds() ?: 0L) + 1)
        saveStop(realmId, deletedAt, ByteArray(0), 0L, RealmStop.State.RELEASED)
        finishErased(realmId)
    }

    /**
     * Whether nothing is left to release: commerce released it, or refused for good (nothing would ever be released on
     * this record, so keeping the master key for it buys nothing).
     */
    private suspend fun release(realmId: String, deletion: RealmDeletion, masterPublicKey: ByteArray): Boolean {
        val entitlements = realmRegistry.sharedRealmEntitlements ?: return false
        return when (entitlements.release(realmId, deletion, masterPublicKey)) {
            SharedRealmEntitlements.Release.RELEASED, SharedRealmEntitlements.Release.REFUSED -> true
            else -> false
        }
    }

    /** Unregisters the realm here. Its rows stay: the hold can still be undone. */
    /**
     * ⚠⚠ A stop another owner device made reaches this one as its synced row, possibly while this device's runtime for
     * the realm is up: the restorer and the join observers leave a stopped realm alone, but nothing takes down one already
     * running, which would keep reconciling and writing into a realm the relay refuses (Codex). Local and cheap, so every
     * cycle, not on the `standing` schedule. Not while `restoring`: the restore itself re-registers the realm.
     */
    private fun deactivateSyncedStops() {
        rows<RealmStop>(IdentityService.Relations.REALM_STOPS)
            .map { it.realmId.get() }
            .filter { realmRegistry.isRegistered(it) && blocksOwnerOps(it) }
            .forEach { deactivate(it) }
    }

    private fun deactivate(realmId: String) {
        realmRegistry.noteRealmEnded(realmId)
        realmRegistry.unregister(realmId)
    }

    private fun deleteCustody(realmId: String, keepMaster: Boolean = false) {
        fun delete(type: String, key: String) {
            val id = DataId.StringDataId.create(executionContext.context, type, key)
            if (executionContext.database.getData(id) != null) executionContext.deleteData(id)
        }
        val memberIds = runCatching { MembershipRecords(executionContext, cryptoManager).members(realmId).keys }
            .getOrDefault(emptySet())
        memberIds.forEach { delete(GrantedMembership.ID, it) }
        rows<AwaitedAcceptance>(IdentityService.Relations.AWAITED_ACCEPTANCES)
            .filter { it.realmId.get() == realmId }
            .forEach { delete(AwaitedAcceptance.ID, it.memberId.get()) }
        rows<ReceivedLeave>(IdentityService.Relations.RECEIVED_LEAVES)
            .filter { it.realmId.get() == realmId }
            .forEach { delete(ReceivedLeave.ID, it.compositeKey.get()) }
        rows<RetainedRealmKey>(IdentityService.Relations.RETAINED_REALM_KEYS)
            .filter { it.sharedRealmId.get() == realmId }
            .forEach { retained ->
                (executionContext.getDataId(retained) as? DataId.StringDataId)?.let { delete(RetainedRealmKey.ID, it.keyValue.get()) }
            }
        delete(Entitlement.ID, realmId)
        delete(Placement.ID, realmId)
        delete(RealmReclaim.ID, realmId)
        delete(RealmRewrap.ID, realmId)
        delete(SharedRealmMembership.ID, realmId)
        // ⚠ Last: until it goes, a crash above leaves a device that can still retry everything.
        if (!keepMaster) delete(OwnedRealmMaster.ID, realmId)
    }

    private fun isDue(realmId: String, now: Long): Boolean = lock.withLock {
        realmId in askNow || now >= (nextCheckAt[realmId] ?: Long.MIN_VALUE)
    }

    /** Stops whose next step is this device's to take, whatever the schedule. */
    private fun pendingRows(): List<String> = rows<RealmStop>(IdentityService.Relations.REALM_STOPS)
        .filter {
            val state = it.state.get()
            state == RealmStop.State.CANCELLING || state == RealmStop.State.RESTORING ||
                (RealmStop.State.isErased(state) && lock.withLock { it.realmId.get() !in cleanedHere }) ||
                (state == RealmStop.State.ERASED && ownedMaster(it.realmId.get()) != null && isDue(it.realmId.get(), nowMs())) ||
                (state == RealmStop.State.HOLDING && isDue(it.realmId.get(), nowMs()))
        }
        .map { it.realmId.get() }

    /** Realms this device holds the master of. */
    private fun ownedRealms(): List<String> = rows<SharedRealmMembership>(IdentityService.Relations.SHARED_REALM_MEMBERSHIPS)
        .filter { it.role.get() == SharedRealmMembership.Role.OWNER }
        .map { it.sharedRealmId.get() }
        .filter { ownedMaster(it) != null }
        .filterNot { RealmStop.State.isErased(stopRow(it)?.state?.get()) }

    private fun sign(realmId: String, deletedAt: Long, master: SyncCryptoManager.KeyPair) = RealmDeletion(
        realmId, deletedAt, cryptoManager.signEd25519(master.privateKey, RealmDeletion.message(realmId, deletedAt)),
    )

    /** The realm's commerce-signed shared-folder record, the relay's share evidence. Expired is fine. */
    private fun shareRecord(realmId: String): ShareRecordEvidence? {
        val row = executionContext.database.getData(
            DataId.StringDataId.create(executionContext.context, Entitlement.ID, realmId),
        ) ?: return null
        val record = EntitlementSignature.fieldsOf(row) ?: return null
        if (record.ownerId != realmId || !StorageTiers.isSharedRealmAllowance(record.productId)) return null
        return ShareRecordEvidence(
            record.ownerId, record.publisherId, record.productId, record.validFrom, record.validUntil, record.signature,
        )
    }

    private fun ownedMaster(realmId: String): SyncCryptoManager.KeyPair? {
        val owned = executionContext.database.getData(
            DataId.StringDataId.create(executionContext.context, OwnedRealmMaster.ID, realmId),
        ) as? OwnedRealmMaster ?: return null
        return SyncCryptoManager.KeyPair(owned.masterPublicKey.get(), owned.masterPrivateKey.get())
    }

    private fun stopRow(realmId: String): RealmStop? = runCatching {
        executionContext.database.getData(
            DataId.StringDataId.create(executionContext.context, RealmStop.ID, realmId),
        ) as? RealmStop
    }.getOrNull()

    private fun saveStop(realmId: String, deletedAt: Long, signature: ByteArray, erasesAt: Long, state: String) {
        executionContext.saveData(RealmStop.create(executionContext.context, realmId, deletedAt, signature, erasesAt, state))
    }

    private fun saveStop(realmId: String, row: RealmStop, state: String) = saveStop(
        realmId, row.deletedAt.toEpochMilliseconds(), row.signature.get(), row.erasesAt.toEpochMilliseconds(), state,
    )

    private inline fun <reified T> rows(relationId: String): List<T> = runCatching {
        executionContext.database.getArrayData(executionContext.relationReference(relationId))
            ?.toList().orEmpty().filterIsInstance<T>()
    }.getOrDefault(emptyList())

    private suspend inline fun runCatchingCancellableUnit(block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            println("SharedRealmStopper -> ${e.message}")
        }
    }

    companion object {
        /** How often an owner device asks the relay about each realm it owns, beyond once per session. */
        const val CHECK_INTERVAL_MS: Long = 24L * 60 * 60 * 1000

        /** How often a stop past its hold is asked about until the relay reports the erasure. */
        const val AFTER_HOLD_RECHECK_MS: Long = 2L * 60 * 1000

        /**
         * How long another owner device's undo step must stand still before this one takes it over ([mayTakeUndoStep]).
         * Far above a restore's few requests, so a live device finishes its own first.
         */
        const val UNDO_TAKEOVER_GRACE_MS: Long = 15L * 60 * 1000

        /** The latest a device takes a stuck undo over: `(1 + this)` graces. */
        const val MAX_TAKEOVER_RANK: Int = 16

        /**
         * [deviceId]'s place among the account's devices ([org.tenshu.identity.Device] rows, by id): what staggers the
         * takeover of a stuck undo step. One not listed (a roster not yet synced) goes last.
         */
        internal fun ownerDeviceRank(executionContext: ExecutionContext, deviceId: String?): Int {
            val ids = runCatching {
                executionContext.database.getArrayData(executionContext.relationReference(IdentityService.Relations.DEVICES))
                    ?.toList().orEmpty().mapNotNull { (it as? org.tenshu.identity.Device)?.deviceId?.get() }.distinct().sorted()
            }.getOrDefault(emptyList())
            val at = deviceId?.let(ids::indexOf) ?: -1
            return if (at >= 0) at else ids.size
        }
    }
}

/**
 * Keeps the later of two [RealmStop] rows ([RealmStop.isLater]), so a device that has not seen a later step of a stop
 * cannot move it back, and an old stop cannot replace a newer one.
 */
class RealmStopMerger : SemanticMerger {

    override val typeId: String = RealmStop.ID

    override fun merge(executionContext: ExecutionContext, existing: Data, incoming: Data): Data {
        val a = stopOrder(incoming) ?: return incoming
        val b = stopOrder(existing) ?: return incoming
        val existingIsLater = if (a.first != b.first) b.first > a.first else RealmStop.State.rank(b.second) > RealmStop.State.rank(a.second)
        return if (existingIsLater) existing else incoming
    }

    /** `(deletedAt, state)` of a row in either representation a merge receives. */
    private fun stopOrder(row: Data): Pair<Long, String>? = runCatching {
        when (row) {
            is org.tenshu.core.entity.Entity<*> -> row.getFieldValue<org.tenshu.core.time.UnixInstant>(RealmStop.Fields.DELETED_AT)
                .toEpochMilliseconds() to row.getFieldValue<org.tenshu.core.TString>(RealmStop.Fields.STATE).get()
            is org.tenshu.core.Composite -> row.getField<org.tenshu.core.time.UnixInstant>(RealmStop.Fields.DELETED_AT)
                .toEpochMilliseconds() to row.getField<org.tenshu.core.TString>(RealmStop.Fields.STATE).get()
            else -> null
        }
    }.getOrNull()
}
