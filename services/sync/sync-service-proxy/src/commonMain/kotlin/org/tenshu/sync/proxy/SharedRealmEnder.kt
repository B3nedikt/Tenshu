package org.tenshu.sync.proxy

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.DataObserver
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.relation.relationReference
import org.tenshu.core.common.security.ownerIdForMasterPublicKey
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.FileService
import org.tenshu.core.file.placement.Placement
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.identity.EndedShare
import org.tenshu.identity.IdentityService
import org.tenshu.identity.Member
import org.tenshu.identity.MemberAuthorityKey
import org.tenshu.identity.MembershipRecord
import org.tenshu.identity.OutboundAcceptance
import org.tenshu.identity.RealmGrantor
import org.tenshu.identity.RetainedRealmKey
import org.tenshu.identity.SharedRealmMembership
import org.tenshu.sync.SyncService
import org.tenshu.sync.common.MemberStanding
import org.tenshu.sync.common.SyncManager
import org.tenshu.sync.common.SyncRelay
import org.tenshu.sync.SyncBlock

/** The points in a cleanup a crash can land between. Exposed for the tests that crash there. */
enum class SharedRealmCleanupStep { JOURNALED, CHECKED, UNREGISTERED, QUEUE_DROPPED, BYTES_DELETED, PERSONAL_ROWS_DELETED }

/** Whether a grant for a realm whose access ended here is a leftover from before the removal. */
internal enum class LeftoverGrant {
    /** Nothing ended here, or the owner signed it after the revocation: an ordinary invitation. */
    NO,

    /** Signed before the revocation: accepting it would re-admit the member under a key the owner never revoked. */
    YES,

    /** Access ended here, but this device cannot yet say when the owner revoked it. ⚠ Neither shown nor dropped. */
    UNKNOWN,
}

/** What the signed records say about this device's member key. */
internal enum class MemberRecordStanding { REVOKED, NOT_REVOKED, UNDECIDED }

/**
 * [standing] of exactly [key]. ⚠⚠ Whoever acts on it passes [key] on: the stored key can change while the
 * caller waits for the grant lock, and a new invitation's key was never judged.
 */
internal class MemberRecordAssessment(
    val standing: MemberRecordStanding,
    val key: ByteArray? = null,
    /**
     * When the owner signed the record, by the owner's clock: the revocation, or for a stopped share the deletion. Set for
     * [MemberRecordStanding.REVOKED]. A grant the owner signed at or before it is a leftover.
     */
    val revokedAt: Long? = null,
    /** Why access ended: [EndedShare.Reason.REMOVED], or [EndedShare.Reason.STOPPED] for a signed *Stop sharing*. */
    val reason: String = EndedShare.Reason.REMOVED,
)

/**
 * Ends this device's access to a shared folder (`shared-realm-lifecycle.md` §5).
 *
 * ⚠⚠ **Only a record signed by the realm master starts this.** A `401` means nothing by itself, since a
 * wiped or misbehaving relay answers the same way, and what follows deletes the user's copy.
 *
 * ⚠⚠ The check runs beside the sync tick and never inside it: cleanup takes the grant lock, and a grant
 * operation can be waiting for a tick.
 *
 * Every step is idempotent, and [EndedShare] is the journal, so a crash resumes at the next tick.
 */
internal class SharedRealmEnder(
    private val sessionContext: SessionContext,
    private val syncManager: SyncManager,
    private val cryptoManager: SyncCryptoManager,
    private val realmRegistry: RealmRegistry,
    private val relay: SyncRelay,
    private val fileDatabase: FileDatabase?,
    private val scope: CoroutineScope,
    private val nowMs: () -> Long,
) {
    private val lock = reentrantLock()
    private val asking = mutableSetOf<String>()
    private val nextAskAt = HashMap<String, Long>()
    // Answers in a row that held no record, by realm: how far [nextAskAt] backs off.
    private val unrecordedAnswers = HashMap<String, Int>()
    private var resuming = false

    // A record is acted on only once a personal pull that began after it was seen has completed. ⚠ It is kept, verified,
    // until then: once the relay erases a stopped realm it may serve no record at all, and the stop still stands.
    private class Sighting(val authority: ByteArray, val atPull: Long, val verified: MemberRecordAssessment)
    private val sightings = HashMap<String, Sighting>()

    /**
     * Whether [realmId] must stay down. ⚠ A stored member key other than the ended one is a re-invitation,
     * which this must never block.
     */
    fun isEnded(realmId: String): Boolean {
        val row = journal(realmId) ?: return false
        val current = authority(realmId)?.publicKey?.get() ?: return true
        return current.contentEquals(row.endedAuthority.get())
    }

    /**
     * A `401` from a realm this device is a member of. ⚠ An answer that holds no record backs the next question off,
     * from [FIRST_ANSWERED_ASK_INTERVAL_MS] doubling to [ANSWERED_ASK_INTERVAL_MS]: the device may be refused for another
     * reason, and a stop that comes later must still be learned within minutes, not after a flat hour.
     */
    fun onRefused(realmId: String) {
        if (realmRegistry.isForgetting) return
        val now = nowMs()
        val mayAsk = lock.withLock {
            if (realmId in asking || now < (nextAskAt[realmId] ?: Long.MIN_VALUE)) false
            else asking.add(realmId)
        }
        if (!mayAsk) return
        scope.launch {
            try {
                val judged = assess(realmId)
                when (judged.standing) {
                    MemberRecordStanding.REVOKED ->
                        realmRegistry.grantOps.withLock {
                            endRevoked(realmId, revokedKey = judged.key!!, revokedAt = judged.revokedAt ?: 0L, reason = judged.reason)
                        }
                    MemberRecordStanding.NOT_REVOKED -> lock.withLock {
                        val misses = (unrecordedAnswers[realmId] ?: 0) + 1
                        unrecordedAnswers[realmId] = misses
                        nextAskAt[realmId] = now + answeredAskInterval(misses)
                    }
                    // No answer yet, or waiting on a personal pull: the next refusal asks again.
                    MemberRecordStanding.UNDECIDED -> Unit
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                println("SharedRealmEnder -> could not check $realmId: ${e.message}")
            } finally {
                lock.withLock { asking.remove(realmId) }
            }
        }
    }

    /** The realm served this device again: whatever refused it before is over, so a later refusal starts afresh. */
    fun onServed(realmId: String) = lock.withLock {
        unrecordedAnswers.remove(realmId)
        nextAskAt.remove(realmId)
    }

    /**
     * Asks the relay and checks the answer here.
     *
     * ⚠⚠ [MemberRecordStanding.REVOKED] is returned only for this device's **current** member key, read after
     * a complete personal pull that began once the record was seen. Another of the user's devices may have
     * accepted a new invitation that has not reached this one, and the old key's genuine revocation must not
     * end that.
     */
    suspend fun assess(realmId: String): MemberRecordAssessment {
        val current = authority(realmId)?.publicKey?.get()
            ?: return MemberRecordAssessment(MemberRecordStanding.NOT_REVOKED)
        val answer = relay.realmStanding(realmId, current, knownMasterPublicKey(realmId))
            ?: return MemberRecordAssessment(MemberRecordStanding.UNDECIDED, current)
        val verdict = answer.verdictFor(
            realmId, current, cryptoManager::verifyEd25519, ::ownerIdForMasterPublicKey,
            capabilityIssuedAt = capabilityIssuedAt(realmId, current),
        )
        if (verdict == MemberStanding.Verdict.FORGED) {
            EnvelopeRejections.record(EnvelopeRejections.Kind.BLOCK_ENVELOPE, "standing:$realmId")
        }
        val fresh = when (verdict) {
            MemberStanding.Verdict.STOPPED -> MemberRecordAssessment(
                MemberRecordStanding.REVOKED, current, answer.realmDeletion?.deletedAt, reason = EndedShare.Reason.STOPPED,
            )
            MemberStanding.Verdict.REVOKED ->
                MemberRecordAssessment(MemberRecordStanding.REVOKED, current, answer.revocation?.revokedAt)
            else -> {
                // SL-7: not removed, so perhaps ending or gone because its owner's account closed (§7.2). Shown only.
                realmRegistry.shareAvailability?.observe(realmId, answer)
                null
            }
        }
        val sighting = lock.withLock {
            val earlier = sightings[realmId]?.takeIf { it.authority.contentEquals(current) }
            when {
                fresh != null -> Sighting(current, earlier?.atPull ?: realmRegistry.personalPulls.observe(), fresh)
                // ⚠⚠ A record seen earlier for this same key outlives an answer without one: the relay's sweep erases a
                // stopped realm, and a key's genuine revocation or stop is never undone (a cancel re-invites under a
                // new key, which the check after the pull catches).
                else -> earlier
            }?.also { sightings[realmId] = it }
        } ?: return MemberRecordAssessment(MemberRecordStanding.NOT_REVOKED, current)
        lock.withLock { unrecordedAnswers.remove(realmId) }
        // ⚠⚠ The wait exists for another of the user's devices, whose newer invitation reaches this one by a personal
        // pull. A personal realm that never reached the relay (no account yet) has no such device and never pulls, so
        // waiting for one would keep a stopped share here for good.
        if (syncManager.personalRealmOnRelay() && !realmRegistry.personalPulls.completeSince(sighting.atPull)) {
            return MemberRecordAssessment(MemberRecordStanding.UNDECIDED, current)
        }
        val afterPull = authority(realmId)?.publicKey?.get()
        if (afterPull == null || !afterPull.contentEquals(current)) {
            lock.withLock { sightings.remove(realmId) }
            return MemberRecordAssessment(MemberRecordStanding.NOT_REVOKED, current)
        }
        return sighting.verified
    }

    /**
     * The `issuedAt` of the capability [authority] was granted under, from this device's stored member key. ⚠⚠ What a
     * stop record must be newer than to end access (§5.1 rule 4); `null` (unreadable) ends nothing on a stop.
     */
    private fun capabilityIssuedAt(realmId: String, authority: ByteArray): Long? {
        val key = authority(realmId) ?: return null
        if (!key.publicKey.get().contentEquals(authority)) return null
        return runCatching {
            org.tenshu.sync.common.membershipCapabilityFromStored(realmId, authority, key.capability.get()).issuedAt
        }.getOrNull()
    }

    /**
     * The realm's master public key, if this device holds a row the master signed (a `Member` row the owner wrote). Sent
     * with the standing question so a stopped realm's record is still served once the relay erased its member history.
     * ⚠ A hint only: whatever comes back is verified against the key's hash, which must be the realm id.
     */
    private fun knownMasterPublicKey(realmId: String): ByteArray? =
        rows<Member>(IdentityService.Relations.MEMBERS)
            .asSequence()
            .filter { it.realmId.get() == realmId }
            .mapNotNull { runCatching { it.signerPublicKey?.get() }.getOrNull() }
            .firstOrNull { ownerIdForMasterPublicKey(it) == realmId }

    /**
     * End access held under [revokedKey], which [assess] judged revoked. ⚠ Call holding the grant lock.
     *
     * ⚠⚠ Nothing happens unless [revokedKey] is still the stored key. A new invitation can be accepted while
     * the caller waited for the lock, and ending that would delete it on every one of the user's devices.
     */
    suspend fun endRevoked(
        realmId: String,
        revokedKey: ByteArray,
        revokedAt: Long,
        reason: String = EndedShare.Reason.REMOVED,
    ) {
        if (realmRegistry.isForgetting) return
        val key = authority(realmId)?.publicKey?.get() ?: return
        if (!key.contentEquals(revokedKey)) return
        lock.withLock {
            sightings.remove(realmId)
            unrecordedAnswers.remove(realmId)
            nextAskAt.remove(realmId)
        }
        val existing = journal(realmId)
        if (existing == null || !existing.endedAuthority.get().contentEquals(key)) {
            // ⚠ The owner's revocation of a member who left is still a leave, on every device of that member.
            val shown = if (reason == EndedShare.Reason.REMOVED && leftUnder(realmId, key)) EndedShare.Reason.LEFT else reason
            writeJournal(
                realmId, folderName(realmId), key, learnedFromRecord = true, cleanedUp = false, revokedAt = revokedAt,
                reason = shown,
            )
        }
        checkpoint(SharedRealmCleanupStep.JOURNALED)
        finish(realmId)
    }

    /**
     * This member chose *Leave* (§6.1): end access under [leavingKey] now, as a removal does. ⚠ Call holding the grant
     * lock. No record is needed: the decision is this user's own, and the leave notice is already queued for the owner.
     */
    suspend fun endLeft(realmId: String, leavingKey: ByteArray) {
        if (realmRegistry.isForgetting) return
        val key = authority(realmId)?.publicKey?.get() ?: return
        if (!key.contentEquals(leavingKey)) return
        lock.withLock { sightings.remove(realmId) }
        // ⚠⚠ No time of this device's own (finding 10): [leftoverGrant] compares it with times the owner's devices
        // signed, and a member clock running ahead would drop the owner's genuine re-invitation as a leftover. `0` makes
        // it learn the owner's own revocation time from the signed record, once the owner has processed the leave; a
        // grant meanwhile stays out of sight, never lost.
        writeJournal(
            realmId, folderName(realmId), key, learnedFromRecord = true, cleanedUp = false, revokedAt = 0L,
            reason = EndedShare.Reason.LEFT,
        )
        checkpoint(SharedRealmCleanupStep.JOURNALED)
        finish(realmId)
    }

    /**
     * *Remove from this device* for a folder the relay says is gone (§7.2, SL-7): end access as a removal does. ⚠ Call
     * holding the grant lock. Returns `false`, changing nothing, unless [ShareAvailabilityTracker] currently reports the
     * folder unavailable and this device is a member of it, never its owner.
     *
     * ⚠⚠ The user's tap is the authority, never the relay's unsigned word, so this runs only from the op. Its journal
     * is written already dismissed: the user just chose this, and no notice says the owner removed them.
     */
    suspend fun endUnavailable(realmId: String): Boolean {
        if (realmRegistry.isForgetting) return false
        if (realmRegistry.shareAvailability?.isUnavailable(realmId) != true) return false
        if (!isMemberRealm(realmId)) return false
        val key = authority(realmId)?.publicKey?.get() ?: return false
        lock.withLock { sightings.remove(realmId) }
        // ⚠⚠ The grant's own time, which the owner signed, never this device's clock (finding 10): no owner revocation
        // will ever come for an erased realm to learn one from, and a member clock ahead of the owner's would drop a
        // later genuine invitation (the relay's unsigned word may have been false) as a leftover.
        writeJournal(
            realmId, folderName(realmId), key, learnedFromRecord = true, cleanedUp = false,
            revokedAt = capabilityIssuedAt(realmId, key) ?: 0L,
            reason = EndedShare.Reason.UNAVAILABLE, dismissed = true,
        )
        checkpoint(SharedRealmCleanupStep.JOURNALED)
        finish(realmId)
        realmRegistry.shareAvailability?.forget(realmId)
        return true
    }

    /** Whether this device holds [realmId] as a member: a membership with the member role, and no realm master. */
    private fun isMemberRealm(realmId: String): Boolean {
        val membership = sessionContext.database.getData(
            DataId.StringDataId.create(sessionContext.context, SharedRealmMembership.ID, realmId),
        ) as? SharedRealmMembership ?: return false
        if (membership.role.get() != SharedRealmMembership.Role.MEMBER) return false
        return sessionContext.database.getData(
            DataId.StringDataId.create(sessionContext.context, org.tenshu.identity.OwnedRealmMaster.ID, realmId),
        ) == null
    }

    /**
     * The realms with a membership row here whose access ended and no newer invitation replaced ([isEnded]), for
     * `GetEndedSharedRealms` (finding 7). ⚠ Never an owned realm.
     */
    fun endedMemberRealms(): List<String> =
        rows<SharedRealmMembership>(IdentityService.Relations.SHARED_REALM_MEMBERSHIPS)
            .filter { it.role.get() == SharedRealmMembership.Role.MEMBER }
            .map { it.sharedRealmId.get() }
            .filter { isEnded(it) }

    /** The realms this device is a member of, for [ShareAvailabilityTracker]. ⚠ Never an owned or an ended realm. */
    fun memberRealms(): List<ShareAvailabilityTracker.MemberRealm> =
        rows<SharedRealmMembership>(IdentityService.Relations.SHARED_REALM_MEMBERSHIPS)
            .map { it.sharedRealmId.get() }
            .filter { isMemberRealm(it) && !realmRegistry.isEnded(it) }
            .mapNotNull { realmId ->
                val key = authority(realmId)?.publicKey?.get() ?: return@mapNotNull null
                ShareAvailabilityTracker.MemberRealm(realmId, key, knownMasterPublicKey(realmId))
            }

    /** Whether this user queued a leave notice under exactly [key] (on any of their devices; the row syncs). */
    private fun leftUnder(realmId: String, key: ByteArray): Boolean =
        (sessionContext.database.getData(
            DataId.StringDataId.create(sessionContext.context, org.tenshu.identity.OutboundLeave.ID, realmId),
        ) as? org.tenshu.identity.OutboundLeave)?.memberAuthorityPublicKey?.get()?.contentEquals(key) == true

    /** A membership or member key tombstone from another of this user's devices: this one follows. */
    fun onPersonalRowDeleted(session: SessionContext, dataId: DataId, origin: WriteOrigin) {
        if (origin != WriteOrigin.SYNC_INGEST || realmRegistry.isForgetting) return
        val id = dataId as? DataId.StringDataId ?: return
        if (id.type.get() != SharedRealmMembership.ID && id.type.get() != MemberAuthorityKey.ID) return
        val realmId = id.keyValue.get()
        val isMemberRealm = (session.database.getData(id) as? SharedRealmMembership)
            ?.let { it.role.get() == SharedRealmMembership.Role.MEMBER }
            ?: (id.type.get() == MemberAuthorityKey.ID)
        if (!isMemberRealm) return
        // An earlier end's journal stays as a guard; a journal for the key ending now is already in hand.
        val current = authority(realmId)?.publicKey?.get()
        val existing = journal(realmId)
        if (existing != null && (current == null || existing.endedAuthority.get().contentEquals(current))) return
        // The same transaction as the delete, so a crash cannot lose the cleanup. ⚠ This device emits no
        // tombstones of its own: it may not have pulled a newer invitation, which they would delete.
        writeJournal(
            realmId,
            folderName(realmId),
            authority(realmId)?.publicKey?.get() ?: ByteArray(0),
            learnedFromRecord = false,
            cleanedUp = false,
            into = session,
        )
    }

    /** Called on every tick. Costs one read when nothing is unfinished. */
    fun resumeUnfinished() {
        if (realmRegistry.isForgetting) return
        dropRuntimesEndedElsewhere()
        if (unfinished().isEmpty()) return
        val start = lock.withLock { if (resuming) false else true.also { resuming = true } }
        if (!start) return
        scope.launch {
            try {
                realmRegistry.grantOps.withLock {
                    unfinished().forEach { row -> finish(row.realmId.get()) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                println("SharedRealmEnder -> cleanup will resume: ${e.message}")
            } finally {
                lock.withLock { resuming = false }
            }
        }
    }

    /**
     * Whether a grant for [realmId] the owner signed at [issuedAt] is a leftover from before the removal.
     *
     * ⚠⚠ A device that only followed another's tombstones has no revocation time of its own, and a leftover
     * synced to it as a card must not be accepted there. It fetches the signed record for the ended key and keeps
     * its time. Until it has one, the answer is [LeftoverGrant.UNKNOWN].
     */
    suspend fun leftoverGrant(realmId: String, issuedAt: Long): LeftoverGrant {
        val row = journal(realmId) ?: return LeftoverGrant.NO
        val revokedAt = row.revokedAt.toEpochMilliseconds().takeIf { it > 0L } ?: learnRevokedAt(row)
            ?: return LeftoverGrant.UNKNOWN
        return if (issuedAt <= revokedAt) LeftoverGrant.YES else LeftoverGrant.NO
    }

    private suspend fun learnRevokedAt(row: EndedShare): Long? {
        val realmId = row.realmId.get()
        val ended = row.endedAuthority.get().takeIf { it.isNotEmpty() } ?: return null
        val answer = relay.realmStanding(realmId, ended, knownMasterPublicKey(realmId)) ?: return null
        // Only a time is wanted here, so any stop the master signed gives one; nothing is deleted on it.
        val verdict = answer.verdictFor(
            realmId, ended, cryptoManager::verifyEd25519, ::ownerIdForMasterPublicKey, capabilityIssuedAt = Long.MIN_VALUE,
        )
        val revokedAt = when (verdict) {
            MemberStanding.Verdict.REVOKED -> answer.revocation?.revokedAt
            MemberStanding.Verdict.STOPPED -> answer.realmDeletion?.deletedAt
            else -> null
        }?.takeIf { it > 0L } ?: return null
        // Kept, so the question is asked once. ⚠ Only onto the same journal: a new invitation may have replaced it.
        sessionContext.database.transaction {
            val current = journal(realmId) ?: return@transaction
            if (!current.endedAuthority.get().contentEquals(ended)) return@transaction
            writeJournal(
                realmId, current.name.get(), ended, current.learnedFromRecord.get(), cleanedUp = current.cleanedUp.get(),
                reason = current.reason.get(), endedAt = current.endedAt.toEpochMilliseconds(), revokedAt = revokedAt,
                dismissed = current.dismissed.get(),
            )
        }
        return revokedAt
    }

    /** A new invitation was accepted here: the notice about the old one no longer applies. */
    fun onRejoined(realmId: String) {
        markSuperseded(realmId)
    }

    /**
     * Retire the journal of an access a newer invitation replaced: its notice goes, nothing more is cleaned.
     * ⚠⚠ Never deleted. It keeps the revocation time that rejects a grant the owner signed before it, and a
     * crash between accepting the new invitation and saving it must not lift that guard.
     */
    private fun markSuperseded(realmId: String) {
        sessionContext.database.transaction {
            val row = journal(realmId) ?: return@transaction
            if (row.cleanedUp.get() && row.dismissed.get()) return@transaction
            writeJournal(
                realmId, row.name.get(), row.endedAuthority.get(), row.learnedFromRecord.get(), cleanedUp = true,
                reason = row.reason.get(), endedAt = row.endedAt.toEpochMilliseconds(),
                revokedAt = row.revokedAt.toEpochMilliseconds(), dismissed = true,
            )
        }
    }

    /**
     * ⚠⚠ iOS route 1 runs one runtime per app over one store. Another app's cleanup ends the realm in that store,
     * but this process still has it registered: it would poll a realm that refuses it, and a download running
     * here would never see the end. So this process drops it too, and deletes the byte directory again.
     */
    private fun dropRuntimesEndedElsewhere() {
        // ⚠ An accept registers the realm a moment before it stores the new key; the next tick catches up.
        if (realmRegistry.grantOps.isLocked) return
        realmRegistry.sharedRealms().forEach { realm ->
            if (realm.masterKeyPair != null || !isEnded(realm.ownerId)) return@forEach
            realmRegistry.noteRealmEnded(realm.ownerId)
            realmRegistry.unregister(realm.ownerId)
            if (isSinglePathSegment(realm.ownerId)) {
                runCatching { fileDatabase?.deleteTree("$SHARED_ROOT/${realm.ownerId}") }
            }
        }
    }

    private suspend fun finish(realmId: String) {
        val row = journal(realmId) ?: return
        val ended = row.endedAuthority.get()
        val stored = authority(realmId)?.publicKey?.get()
        if (stored != null && !stored.contentEquals(ended)) {
            // A newer invitation arrived first. It keeps everything this cleanup would have removed.
            markSuperseded(realmId)
            return
        }
        checkpoint(SharedRealmCleanupStep.CHECKED)
        // ⚠ Counted before the unregister and the deletes: a download checks this after writing.
        realmRegistry.noteRealmEnded(realmId)
        realmRegistry.unregister(realmId)
        realmRegistry.keyRequests.adopted(realmId)
        checkpoint(SharedRealmCleanupStep.UNREGISTERED)

        dropOutboundQueue(realmId)
        syncManager.removeRealmDeviceKey(realmId)
        checkpoint(SharedRealmCleanupStep.QUEUE_DROPPED)

        deleteRealmContent(realmId)
        // ⚠⚠ The browser's store deletes in the background: the journal must not say "done" before it has.
        fileDatabase?.awaitWrites()
        checkpoint(SharedRealmCleanupStep.BYTES_DELETED)

        // ⚠⚠ Checked again in the same transaction as the deletes and the "done" record: a new invitation's key can
        // arrive by ingest during the walk above. These rows are keyed by realm id alone, so deleting them would
        // delete it, and a "done" record written after it arrived would mark the restored share ended.
        val stillEnded = sessionContext.database.transaction {
            val now = authority(realmId)?.publicKey?.get()
            if (now != null && !now.contentEquals(ended)) {
                markSuperseded(realmId)
                false
            } else {
                // ⚠⚠ Locally, never as tombstones. Every member device is purged by the revocation and ends itself on
                // its own `401`. A tombstone from here, stamped after another device accepted a new invitation,
                // would delete that invitation, because these rows are keyed by realm id alone.
                deletePersonalRows(realmId, WriteOrigin.SYNC_INGEST)
                writeJournal(
                    realmId, row.name.get(), ended, row.learnedFromRecord.get(), cleanedUp = true,
                    reason = row.reason.get(), endedAt = row.endedAt.toEpochMilliseconds(),
                    revokedAt = row.revokedAt.toEpochMilliseconds(), dismissed = row.dismissed.get(),
                )
                true
            }
        }
        if (!stillEnded) return
        checkpoint(SharedRealmCleanupStep.PERSONAL_ROWS_DELETED)
        lock.withLock { nextAskAt.remove(realmId) }
    }

    private fun dropOutboundQueue(realmId: String) {
        val queue = ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(
                context = sessionContext.context,
                type = SyncBlock.ID,
                relationId = RealmRegistry.pendingBlocksRelationId(SyncService.Collections.PENDING_BLOCKS, realmId),
            ),
            isEntity = false,
            elementSchemaId = SyncBlock.ID,
        )
        sessionContext.database.getArrayData(queue)?.toList().orEmpty().filterIsInstance<SyncBlock>().forEach { block ->
            val dataId = sessionContext.getDataId(block) ?: return@forEach
            sessionContext.database.transaction {
                sessionContext.database.removeFromArray(queue, dataId)
                sessionContext.deleteRetiredBlock(block)
            }
        }
    }

    /**
     * Rows are deleted as ingest would, so nothing is emitted into a realm this device has left. Also how an owner device
     * drops a stopped realm's rows once the relay erased it (§6.2).
     */
    internal fun deleteRealmContent(realmId: String) {
        val visited = mutableSetOf<String>()
        fun walk(parentFileId: String) {
            children(realmId, parentFileId).forEach { child ->
                val fileId = child.textField(SharedFile.Field.FILE_ID) ?: return@forEach
                if (!visited.add(fileId)) return@forEach
                walk(fileId)
                sessionContext.deleteData(
                    DataId.StringDataId.create(
                        sessionContext.context, SharedFile.ID, SharedFile.compositeKey(realmId, fileId),
                    ),
                    WriteOrigin.SYNC_INGEST,
                )
            }
        }
        walk(SharedFile.ROOT_PARENT)
        // Soft-deleted rows sit under their sentinel parent, and one whose old folder is gone is reached only here.
        walk(SharedFile.REMOVED_PARENT)
        // ⚠⚠ The whole directory, so a partial download or a file whose row never arrived goes too.
        // ⚠ A store that cannot do this fails the step: the notice must not say the copy is gone.
        check(isSinglePathSegment(realmId)) { "a realm id that is not one path segment" }
        check(fileDatabase?.deleteTree("$SHARED_ROOT/$realmId") != false) { "could not delete the realm's files" }

        rows<Member>(IdentityService.Relations.MEMBERS)
            .filter { it.realmId.get() == realmId }
            .forEach { member ->
                sessionContext.deleteData(
                    DataId.StringDataId.create(
                        sessionContext.context, Member.ID, Member.compositeKey(realmId, member.memberId.get()),
                    ),
                    WriteOrigin.SYNC_INGEST,
                )
            }
        rows<MembershipRecord>(IdentityService.Relations.MEMBERSHIP_RECORDS)
            .filter { it.realmId.get() == realmId }
            .forEach { record ->
                sessionContext.getDataId(record)?.let { sessionContext.deleteData(it, WriteOrigin.SYNC_INGEST) }
            }
    }

    /**
     * ⚠⚠ Membership first and the member key last. Another device reads the key when the membership's
     * tombstone reaches it, and that key is what its journal must name.
     */
    private fun deletePersonalRows(realmId: String, origin: WriteOrigin) {
        fun delete(type: String, key: String) {
            val id = DataId.StringDataId.create(sessionContext.context, type, key)
            if (sessionContext.database.getData(id) != null) sessionContext.deleteData(id, origin)
        }
        delete(SharedRealmMembership.ID, realmId)
        rows<RetainedRealmKey>(IdentityService.Relations.RETAINED_REALM_KEYS)
            .filter { it.sharedRealmId.get() == realmId }
            .forEach { retained ->
                sessionContext.getDataId(retained)?.let { id ->
                    (id as? DataId.StringDataId)?.let { delete(RetainedRealmKey.ID, it.keyValue.get()) }
                }
            }
        delete(RealmGrantor.ID, realmId)
        delete(OutboundAcceptance.ID, realmId)
        delete(Placement.ID, realmId)
        delete(MemberAuthorityKey.ID, realmId)
    }

    private fun checkpoint(step: SharedRealmCleanupStep) {
        realmRegistry.cleanupCheckpoint?.invoke(step)
    }

    private fun folderName(realmId: String): String =
        children(realmId, SharedFile.ROOT_PARENT).firstOrNull()?.textField(SharedFile.Field.NAME).orEmpty()

    private fun children(realmId: String, parentFileId: String): List<Data> {
        val ref = ArrayDatabaseReference(
            arrayId = DataId.EntityPropertyDataId.create(
                context = sessionContext.context,
                type = TList.ID,
                parentEntity = DataId.StringDataId.create(
                    sessionContext.context, SharedFile.ID, SharedFile.compositeKey(realmId, parentFileId),
                ),
                propertyId = SharedFile.CHILDREN_RELATION_ID,
            ),
            isEntity = false,
            elementSchemaId = SharedFile.ID,
        )
        return sessionContext.getArrayData(ref)?.toList().orEmpty()
    }

    private fun Data.textField(fieldId: String): String? = runCatching {
        when (this) {
            is Entity<*> -> getFieldValue<TString>(fieldId).get()
            is org.tenshu.core.Composite -> getField<TString>(fieldId).get()
            else -> null
        }
    }.getOrNull()

    private inline fun <reified T> rows(relationId: String): List<T> = runCatching {
        sessionContext.database.getArrayData(sessionContext.relationReference(relationId))
            ?.toList().orEmpty().filterIsInstance<T>()
    }.getOrDefault(emptyList())

    private fun unfinished(): List<EndedShare> =
        rows<EndedShare>(IdentityService.Relations.ENDED_SHARES).filterNot { it.cleanedUp.get() }

    private fun journalId(realmId: String) =
        DataId.StringDataId.create(sessionContext.context, EndedShare.ID, realmId)

    private fun journal(realmId: String): EndedShare? =
        runCatching { sessionContext.database.getData(journalId(realmId)) as? EndedShare }.getOrNull()

    private fun authority(realmId: String): MemberAuthorityKey? = sessionContext.database.getData(
        DataId.StringDataId.create(sessionContext.context, MemberAuthorityKey.ID, realmId),
    ) as? MemberAuthorityKey

    private fun writeJournal(
        realmId: String,
        name: String,
        authority: ByteArray,
        learnedFromRecord: Boolean,
        cleanedUp: Boolean,
        reason: String = EndedShare.Reason.REMOVED,
        endedAt: Long = nowMs(),
        revokedAt: Long = 0L,
        dismissed: Boolean = false,
        into: SessionContext = sessionContext,
    ) {
        into.saveData(
            EndedShare.create(
                context = into.context,
                realmId = realmId,
                name = name,
                reason = reason,
                endedAt = endedAt,
                endedAuthority = authority,
                revokedAt = revokedAt,
                learnedFromRecord = learnedFromRecord,
                cleanedUp = cleanedUp,
                dismissed = dismissed,
            ),
        )
    }

    private fun isSinglePathSegment(id: String): Boolean =
        id.isNotEmpty() && id != "." && id != ".." && id.none { it == '/' || it == '\\' || it == '\u0000' }

    private companion object {
        const val SHARED_ROOT = "/.shared"
        const val FIRST_ANSWERED_ASK_INTERVAL_MS = 2L * 60L * 1000L
        const val ANSWERED_ASK_INTERVAL_MS = 60L * 60L * 1000L

        fun answeredAskInterval(misses: Int): Long =
            minOf(FIRST_ANSWERED_ASK_INTERVAL_MS shl minOf(misses - 1, 10), ANSWERED_ASK_INTERVAL_MS)
    }
}

/**
 * Journals that access to a member realm ended when a membership is deleted by ingest. One copy per
 * sync engine, on the proxy's store-wide registry (`core-session-proxy-context.md` SC1b), built on
 * the proxy caller, which the journal is written through inside the delete's transaction; the
 * engine's `SyncObserver` is on the same registry, so it sees the journal row.
 */
internal class SharedRealmEndObserver(
    internal val sessionContext: SessionContext,
    private val realmRegistry: RealmRegistry,
) : DataObserver {
    override fun onDataSaved(data: Data, origin: WriteOrigin) = Unit

    override fun onDataDeleted(dataId: DataId, origin: WriteOrigin) = Unit

    override fun beforeDataDeleted(dataId: DataId, origin: WriteOrigin) {
        realmRegistry.sharedRealmEnder?.onPersonalRowDeleted(sessionContext, dataId, origin)
    }
}

/** For a download or stream of [realmId]: whether access ended after it began. */
internal fun RealmRegistry?.endWatch(realmId: String): () -> Boolean {
    val registry = this ?: return { false }
    val startedAt = registry.endCount(realmId)
    // ⚠⚠ The store too: on iOS route 1 another app's process can end the realm, and this process's count moves
    // only on its next tick.
    return { registry.endCount(realmId) != startedAt || registry.sharedRealmEnder?.isEnded(realmId) == true }
}
