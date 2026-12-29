package org.tenshu.sync.relay

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.tenshu.core.common.entitlement.StorageTiers
import org.tenshu.core.common.security.Ed25519Backend
import org.tenshu.core.common.security.ownerIdForMasterPublicKey
import org.tenshu.identity.EntitlementSignature
import org.tenshu.sync.common.RealmDeletion
import org.tenshu.sync.common.RealmDeletionCancel
import org.tenshu.sync.common.ShareRecordEvidence
import org.tenshu.sync.relay.auth.DeviceRevocation
import org.tenshu.sync.relay.mailbox.MembershipRegistry
import org.tenshu.sync.relay.mailbox.RealmEndRegistry
import org.tenshu.sync.relay.mailbox.RealmEndRegistry.State
import org.tenshu.sync.relay.mailbox.RealmRegistry

/**
 * *Stop sharing* at the relay (`shared-realm-lifecycle.md` §6.2, threat model T-GR-07): a master-signed
 * `RealmDeletion` ends every member's access at once and erases the realm after a hold, unless a
 * master-signed `RealmDeletionCancel` naming the same deletion arrives first.
 *
 * ⚠⚠ **What stands between a signature and an erasure.** A personal realm has a master key too, and its master is
 * whoever holds the recovery phrase: a stop must never erase one, and the master itself must not be able to make a
 * personal realm look shared.
 *  1. **The signature**, checked against the realm's stored master key, never one the request carries.
 *  2. **Not personal.** A realm any account's bearer token was ever presented for is personal
 *     ([isPersonalRealm]) ⇒ `403 personal_realm`. Only a personal realm writes with a token.
 *  3. **Share evidence the master cannot mint.** With an A29 issuer key configured (every production relay), only
 *     a commerce-signed shared-folder record naming the realm counts: its expiry is not checked, so a lapsed share
 *     can still be stopped, and commerce issues none for a realm id that is an account's own. ⚠⚠ Member history is
 *     **not** evidence there: a revocation or an admission needs only the master's signature, so a phrase thief
 *     could make one for a personal realm and then stop it (independent review, 2026-11-25). Only a relay with no
 *     issuer key (a dev relay, which enforces nothing) falls back to member history. Neither ⇒ `not_a_share`.
 *  4. **The hold** ([holdMs], 7 days by default). The erasure runs only from [sweep], and a cancel within it
 *     stops it. ⚠ A cancel quotes the exact `deletedAt`; that deletion and every older one are then refused,
 *     or anyone could undo the cancel by re-posting the deletion `standing` serves.
 *
 * Everything runs under one lock: the relay is a single process, and a stop, a cancel and the sweep must
 * each see the record the previous one wrote. (The sweep deletes the bytes outside it.) House Rule 1: signatures, public keys and opaque ids only.
 */
class RealmEnds(
    private val records: RealmEndRegistry,
    private val realms: RealmRegistry,
    private val membership: MembershipRegistry,
    private val deviceRevocation: DeviceRevocation,
    private val erasure: AccountErasure,
    private val ed25519: Ed25519Backend,
    /** The A29 issuer key a share record must verify under, or null: then only member history counts. */
    private val shareRecordIssuerKey: ByteArray?,
    private val holdMs: Long,
    private val nowMs: () -> Long = System::currentTimeMillis,
    /** Whether [realmId] is someone's personal realm (`AccountWitnessRegistry.hasAnyWitness`). */
    private val isPersonalRealm: (realmId: String) -> Boolean = { false },
    /** When the snapshot this database was restored from was taken; null when it never was one. */
    private val restoredFromSnapshotAtMs: Long? = null,
) {
    private val lock = ReentrantLock()

    /** Realms whose last erasure threw, the longest untried first. [sweep]'s alone, which one thread runs. */
    private val failed = LinkedHashSet<String>()

    /**
     * ⚠⚠ One per realm, held by a stop from its floor read through the purge and by `/admit` from recording the
     * capability through its last hold check ([admitting], Codex). Otherwise an admission could record a capability just
     * after the floor read and pass its check just before the hold is recorded: the stop then holds a deletion older than
     * a capability in effect, which that member ignores. Per realm, not [lock], so no admission waits behind the sweep
     * erasing some other realm. Order: [lock] before a realm's, never the reverse.
     */
    private val realmLocks = java.util.concurrent.ConcurrentHashMap<String, ReentrantLock>()

    private fun realmLock(realmId: String): ReentrantLock = realmLocks.computeIfAbsent(realmId) { ReentrantLock() }

    /** Runs [block] serialised against any stop of [realmId] (see [realmLocks]). ⚠ No suspension inside. */
    fun <T> admitting(realmId: String, block: () -> T): T = realmLock(realmId).withLock(block)

    /** Whether an admission (or a stop) is waiting for [realmId]'s lock. For a test to order a race by. */
    internal fun hasWaiterFor(realmId: String): Boolean = realmLocks[realmId]?.hasQueuedThreads() == true

    sealed interface StopOutcome {
        data object NotFound : StopOutcome
        data object BadSignature : StopOutcome
        data object NotAShare : StopOutcome

        /** A personal realm: no stop may erase it. */
        data object PersonalRealm : StopOutcome
        data class Cancelled(val cancelledThrough: Long) : StopOutcome

        /** Not newer than a current member's capability ([floor]): that member would ignore it. Sign one past it. */
        data class Stale(val floor: Long) : StopOutcome
        data class Holding(val record: RealmEndRegistry.Record) : StopOutcome
        data class Erased(val record: RealmEndRegistry.Record) : StopOutcome
    }

    /**
     * [CANCELLED]: this request lifted the hold. [ALREADY_CANCELLED]: an earlier one did (idempotent). ⚠⚠ Told apart so
     * that only the owner device whose cancel lifted the hold restores the share: two devices both restoring rotate the
     * key twice from the same one, and fork it (share lifecycle's final review, finding 2).
     */
    enum class CancelOutcome { CANCELLED, ALREADY_CANCELLED, ERASED, NO_STOP, DIFFERENT_STOP, BAD_SIGNATURE }

    fun stop(deletion: RealmDeletion, shareRecord: ShareRecordEvidence?): StopOutcome = lock.withLock {
        val realmId = deletion.realmId
        val existing = records.get(realmId)
        val live = realms.get(realmId)
        val master = live?.masterPublicKey ?: existing?.masterPublicKey ?: return StopOutcome.NotFound
        if (!deletion.isSignedBy(master, ed25519::verify, ::ownerIdForMasterPublicKey)) return StopOutcome.BadSignature
        if (existing != null) {
            if (existing.state == State.ERASED) return StopOutcome.Erased(existing)
            // ⚠⚠ A closure erased the realm during the hold (SL-7's master proof, `AccountErasure`): it is gone, whatever
            // the record still says. Answering `holding` would keep every owner device waiting on a hold that ends in
            // nothing to erase, and a cancel would bring back a realm that no longer exists. ⚠⚠ Only a HOLDING record: a
            // cancelled one marked erased would have `standing` serve a deletion the owner undid (see [cancel]).
            if (existing.state == State.HOLDING && realms.isErased(realmId)) return StopOutcome.Erased(asErased(existing))
            val through = existing.cancelledThrough
            // ⚠⚠ Before HOLDING: a cancelled deletion re-posted must never start a hold again.
            if (through != null && deletion.deletedAt <= through) return StopOutcome.Cancelled(through)
            // Re-posting changes nothing: the first stop's hold stands. ⚠⚠ But the purge runs again (Codex): a crash, or a
            // revocation that threw, after the hold was recorded would otherwise leave a member device reading until the
            // erasure. Idempotent, and commerce's release sweep re-posts every pass, so it finishes on its own.
            // ⚠⚠ Not for a newer deletion on a restored relay ([mayHaveBeenCancelled]): the owner signed that one after the
            // stop on record, so it is the confirmation the old hold lacks, and it starts its own.
            if (existing.state == State.HOLDING && !(mayHaveBeenCancelled(existing) && deletion.deletedAt > existing.deletedAt)) {
                purgeMemberDevices(realmId)
                return StopOutcome.Holding(existing)
            }
        }
        // A realm erased some other way (account closure) has nothing left to stop.
        if (live == null) return StopOutcome.NotFound
        if (isPersonalRealm(realmId)) return StopOutcome.PersonalRealm
        // A stop on record that still holds was accepted on that evidence; an owner device's re-post carries none.
        if (existing?.state != State.HOLDING && !hasShareEvidence(realmId, shareRecord)) return StopOutcome.NotAShare
        // ⚠⚠ A member's app ends only on a deletion newer than its own capability. The signing device's clock, or its
        // view of who was granted, can be behind: the relay sees every admitted capability, so it holds the floor. An
        // admission with no capability on record (an older relay image made it) counts as issued now.
        realmLock(realmId).withLock { holdPastFloor(realmId, master, deletion, existing) }
    }

    private fun holdPastFloor(
        realmId: String,
        master: ByteArray,
        deletion: RealmDeletion,
        existing: RealmEndRegistry.Record?,
    ): StopOutcome {
        membership.newestAdmittedCapability(realmId, unknownAt = nowMs())?.let { floor ->
            if (deletion.deletedAt <= floor) return StopOutcome.Stale(floor)
        }
        val record = RealmEndRegistry.Record(
            realmId = realmId,
            masterPublicKey = master,
            deletedAt = deletion.deletedAt,
            signature = deletion.signature,
            erasesAt = nowMs() + holdMs,
            state = State.HOLDING,
            cancelledThrough = existing?.cancelledThrough,
            erasedAt = null,
        )
        // ⚠ Recorded before the purge: from here every write and admission is refused, so a member device the
        // purge has not reached yet cannot write in the gap.
        records.put(record)
        purgeMemberDevices(realmId)
        return StopOutcome.Holding(record)
    }

    /** Access ends at once. The admission rows stay, so `standing` can still answer a member by its key. */
    private fun purgeMemberDevices(realmId: String) {
        membership.memberDevices(realmId).forEach { deviceRevocation.revokeMemberDevice(realmId, it) }
    }

    fun cancel(cancel: RealmDeletionCancel): CancelOutcome = lock.withLock {
        val realmId = cancel.realmId
        val existing = records.get(realmId)
        val master = existing?.masterPublicKey ?: realms.get(realmId)?.masterPublicKey
            ?: return if (realms.isErased(realmId)) CancelOutcome.ERASED else CancelOutcome.NO_STOP
        val genuine = ownerIdForMasterPublicKey(master) == realmId &&
            runCatching { ed25519.verify(master, cancel.signedMessage(), cancel.signature) }.getOrDefault(false)
        if (!genuine) return CancelOutcome.BAD_SIGNATURE
        // ⚠⚠ Erased by a closure while a stop held (or after a cancel): nothing is left to restore, so never `cancelled`,
        // which would have the owner device re-register, revoke and rotate a realm the relay no longer has. ⚠⚠ A cancelled
        // record stays cancelled: marked erased, `standing` would serve its master-signed deletion, and members would
        // delete their copies on a stop the owner undid, where a closure only ever asks them (§7.2, R6).
        if (realms.isErased(realmId)) {
            return CancelOutcome.ERASED
        }
        if (existing == null) return CancelOutcome.NO_STOP
        when {
            existing.state == State.ERASED -> CancelOutcome.ERASED
            existing.state == State.HOLDING && existing.deletedAt == cancel.deletedAt -> {
                records.put(
                    existing.copy(
                        state = State.CANCELLED,
                        cancelledThrough = maxOf(existing.cancelledThrough ?: Long.MIN_VALUE, cancel.deletedAt),
                    ),
                )
                CancelOutcome.CANCELLED
            }
            existing.state == State.CANCELLED && (existing.cancelledThrough ?: Long.MIN_VALUE) >= cancel.deletedAt ->
                CancelOutcome.ALREADY_CANCELLED
            else -> CancelOutcome.DIFFERENT_STOP
        }
    }

    /**
     * [record] as erased now, for the answer only. ⚠⚠ Never stored: [sweep] comes back for bytes an erasure could not
     * delete, this one's or an account closure's, only while the record says HOLDING.
     */
    private fun asErased(record: RealmEndRegistry.Record): RealmEndRegistry.Record =
        record.copy(state = State.ERASED, erasedAt = nowMs())

    /** Whether [realmId] takes no writes: its share is stopped and within the hold. */
    fun isHolding(realmId: String): Boolean = records.get(realmId)?.state == State.HOLDING

    /**
     * Whether a member capability of [realmId] issued at [issuedAt] must not be admitted: none is while a stop
     * holds, and after a cancel none issued at or before the cancelled deletion (previous members stay out, §6.2).
     */
    fun refusesCapability(realmId: String, issuedAt: Long): Boolean {
        val record = records.get(realmId) ?: return false
        if (record.state != State.CANCELLED) return true
        val through = record.cancelledThrough ?: return false
        return issuedAt <= through
    }

    /**
     * The stop record `standing` may hand to this caller, or null. ⚠ A cancelled stop is never served, and a
     * standing one only to a caller who names the realm's master key or one of its member authorities: else
     * the route would tell anyone holding a realm id that it was stopped.
     */
    fun visibleTo(realmId: String, memberAuthorityPublicKey: ByteArray?, masterPublicKey: ByteArray?): RealmEndRegistry.Record? {
        val record = records.get(realmId) ?: return null
        if (!namesTheRealm(realmId, memberAuthorityPublicKey, masterPublicKey)) return null
        // Erased by a closure during the hold: nothing to wait for, whatever the record still says.
        if (record.state == State.HOLDING && realms.isErased(realmId)) return asErased(record)
        return record.takeIf { it.state != State.CANCELLED }
    }

    /** [RealmEndRegistry.Record.cancelledThrough], served only to a caller that named the master key. */
    fun cancelledThroughFor(realmId: String, masterPublicKey: ByteArray?): Long? {
        if (masterPublicKey == null || ownerIdForMasterPublicKey(masterPublicKey) != realmId) return null
        return records.get(realmId)?.cancelledThrough
    }

    /**
     * Whether a `standing` caller has shown a tie to [realmId]: it named the master key the realm id hashes from, or a
     * member authority admitted to it or revoked from it. ⚠ Past an erasure only the first holds: member history goes.
     */
    fun namesTheRealm(realmId: String, authority: ByteArray?, master: ByteArray?): Boolean {
        if (master != null && ownerIdForMasterPublicKey(master) == realmId) return true
        if (authority == null) return false
        return membership.admittedDevices(realmId, authority).isNotEmpty() ||
            membership.revocationOf(realmId, authority) != null
    }

    /**
     * ⚠⚠ A hold that was running when the snapshot was taken may have been cancelled since, and nothing says so any more:
     * the owner's devices have been told it worked and do not ask again. Erasing on it would delete a share in use. A hold
     * that begins after the snapshot is this relay's own. An older one is confirmed by the owner stopping the share again
     * ([stop]), or by an operator starting the hold anew (`docs/how-to/back-up-the-relay-database.md`).
     */
    private fun mayHaveBeenCancelled(record: RealmEndRegistry.Record): Boolean =
        restoredFromSnapshotAtMs != null && record.erasesAt - holdMs <= restoredFromSnapshotAtMs && !realms.isErased(record.realmId)

    /** How many stops wait for an operator after a restore ([mayHaveBeenCancelled]). */
    fun awaitingConfirmation(): Int = records.dueForErasure(Long.MAX_VALUE).count(::mayHaveBeenCancelled)

    /**
     * Erase every realm whose hold ran out. Returns how many. The record stays, marked erased.
     *
     * ⚠⚠ Only the rows go under [lock]; the log and the bytes are deleted without it. A stop and a cancel take [lock] on the threads
     * that answer requests, a cancel before anything about it is verified, and deleting a share's bytes can take minutes.
     * No cancel can slip in between: once the rows are gone, [RealmRegistry.isErased] answers it.
     *
     * ⚠ A realm that fails is left HOLDING and tried again later, after the ones that did not and after those that
     * failed before it: two that can never be erased would otherwise take every pass. Two in a row end the pass: the
     * blob store is down, and each try waits for it with the database lock held.
     */
    fun sweep(): Int {
        val now = nowMs()
        val due = records.dueForErasure(now).filterNot(::mayHaveBeenCancelled).map { it.realmId }
        failed.retainAll(due.toSet())
        var erased = 0
        var failedInARow = 0
        for (realmId in due.filter { it !in failed } + failed) {
            try {
                if (eraseIfDue(realmId, now)) erased++
                failed -= realmId
                failedInARow = 0
            } catch (e: Exception) {
                println("RealmEnds -> erasing ${realmId.take(12)}… failed, next pass retries: ${e.message}")
                failed -= realmId
                failed += realmId
                if (++failedInARow == MAX_FAILED_ERASURES_IN_A_ROW) break
            }
        }
        return erased
    }

    private fun eraseIfDue(realmId: String, now: Long): Boolean {
        fun due(): RealmEndRegistry.Record? = records.get(realmId)?.takeIf { it.state == State.HOLDING && it.erasesAt <= now }
        lock.withLock {
            // ⚠ Read again under the lock: a cancel may have lifted the hold since the list was made.
            if (due() == null) return false
            erasure.eraseOwnerRows(realmId)
        }
        erasure.eraseOwnerLogAndBytes(realmId)
        lock.withLock { due()?.let { records.put(it.copy(state = State.ERASED, erasedAt = now)) } }
        return true
    }

    private fun hasShareEvidence(realmId: String, shareRecord: ShareRecordEvidence?): Boolean {
        // ⚠⚠ Member history only on a relay that trusts no issuer: the master can mint it (see the class KDoc).
        val issuer = shareRecordIssuerKey ?: return membership.hasMemberHistory(realmId)
        val record = shareRecord ?: return false
        if (record.ownerId != realmId || !StorageTiers.isSharedRealmAllowance(record.productId)) return false
        // ⚠ Expiry is deliberately not checked: a lapsed share must still be stoppable.
        val message = EntitlementSignature.message(
            record.ownerId, record.publisherId, record.productId, record.validFrom, record.validUntil,
        )
        return runCatching { ed25519.verify(issuer, message, record.signature) }.getOrDefault(false)
    }

    private companion object {
        const val MAX_FAILED_ERASURES_IN_A_ROW: Int = 2
    }
}
