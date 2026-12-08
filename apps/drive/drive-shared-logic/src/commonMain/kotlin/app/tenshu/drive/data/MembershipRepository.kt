package app.tenshu.drive.data

import app.tenshu.error.ErrorCopyKey
import app.tenshu.error.errorCopyKey

import org.tenshu.core.GenericError
import org.tenshu.core.TError
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.entity.get
import org.tenshu.core.fold
import org.tenshu.identity.Member
import org.tenshu.identity.client.identityService
import org.tenshu.identity.contactFingerprint
import org.tenshu.identity.dismissEndedShare
import org.tenshu.identity.getEndedShares
import org.tenshu.identity.getRealmStops
import org.tenshu.identity.displayName
import org.tenshu.identity.getRealmMembers
import org.tenshu.identity.getRealmInvitations
import org.tenshu.identity.getPendingAcceptances
import org.tenshu.identity.memberId
import org.tenshu.identity.role
import org.tenshu.sync.acceptSharedRealmGrant
import org.tenshu.sync.client.syncService
import org.tenshu.sync.declinePendingGrant
import org.tenshu.sync.grantSharedRealmMembership
import org.tenshu.sync.pollPendingGrants
import org.tenshu.sync.removeSharedRealmMember
import org.tenshu.sync.leaveSharedRealm
import org.tenshu.sync.getShareAvailability
import org.tenshu.sync.removeUnavailableShare
import org.tenshu.sync.stopSharingRealm
import org.tenshu.sync.undoStopSharingRealm

/**
 * Drive's surface over the GR-3 shared-realm membership ops
 * (`docs/proposals/shared-realm-membership-grant.md` §11). The cross-user
 * *grant / accept / roster* actions sit at the seam between
 * [ContactsRepository] (who the contact is) and [FilesRepository] (which folder
 * backs the realm), so they get their own thin repository rather than bloating
 * either. Wraps `SyncService` (grant/accept) + `IdentityService.getRealmMembers`.
 *
 * GR-6 made owner grant/remove durable across sessions (the realm master key is
 * persisted, no longer same-session in-memory only) and adds *remove* + the inbound
 * *poll / decline* of quarantined pending grants.
 */
interface MembershipRepository {

    /**
     * Grant connected contact [personId] membership of shared realm [realmId]
     * (`grantSharedRealmMembership`). [label] is advisory (the folder name).
     * The op returns the minted A26 public key (needed for removal); GR-4 has no
     * removal flow, so it is discarded here — GR-5 stashes it durably.
     */
    suspend fun grant(realmId: String, personId: String, label: String): RepositoryResult<Unit>

    /**
     * Pick up + accept a grant waiting from [grantorFingerprint]
     * (`acceptSharedRealmGrant`, the GR-3 single-op pickup+accept). Returns the
     * joined realm id on success; a failure carries the relay/derivation error
     * (e.g. no grant blob at the derived address — "nothing shared yet").
     */
    suspend fun accept(grantorFingerprint: String): RepositoryResult<String>

    /**
     * The in-realm member roster of [realmId] (`getRealmMembers`, the Q25 Member
     * records — GR-3 §9.2). Backs the *Manage access* Members section.
     */
    suspend fun members(realmId: String): RepositoryResult<List<MemberModel>>

    /**
     * The grants of [realmId] still waiting for their member's acceptance (`getRealmInvitations` — the
     * "invited" state, `shared-realm-membership-records.md` §3.4). Owner-side: empty on a member's device.
     */
    suspend fun invitations(realmId: String): RepositoryResult<List<InvitationModel>>

    /**
     * The realms this member accepted whose acceptance the relay refused for want of an account (`402`,
     * `ENTITLEMENT_ENFORCE`; `getPendingAcceptances`). The acceptance stays queued and goes through once an
     * account exists — this only lets the app say so. Member-side; empty by default.
     */
    suspend fun realmsAwaitingAccount(): RepositoryResult<Set<String>> = RepositoryResult.Success(emptySet())

    /**
     * Remove member [memberId] from shared realm [realmId] (`removeSharedRealmMember`,
     * GR-6): revokes the member at the relay (purges their devices) and tombstones
     * their roster rows. Owner-only. Kr rotation is GR-7.
     */
    suspend fun remove(realmId: String, memberId: String): RepositoryResult<Unit>

    /**
     * Sweep grantable contacts' grant addresses for waiting grants and return the
     * full quarantined set (`pollPendingGrants`, GR-6). Backs the *Shared with me*
     * pending-grant cards.
     */
    suspend fun pollPendingGrants(): RepositoryResult<List<PendingGrantModel>>

    /**
     * Decline (discard) the quarantined grant from [grantorFingerprint]
     * (`declinePendingGrant`, GR-6).
     */
    suspend fun declinePendingGrant(grantorFingerprint: String): RepositoryResult<Unit>

    /** Shared folders this device lost access to (`shared-realm-lifecycle.md` §5.4). */
    suspend fun endedShares(): RepositoryResult<List<EndedShareModel>> = RepositoryResult.Success(emptyList())

    /** The user has read the notice for [realmId]. */
    suspend fun dismissEndedShare(realmId: String): RepositoryResult<Unit> = RepositoryResult.Success(Unit)

    /**
     * Leave the shared folder [realmId] as a member (`leaveSharedRealm`, `shared-realm-lifecycle.md` §6.1). Removes its
     * copy from this device; the owner's next sync removes the member.
     */
    suspend fun leave(realmId: String): RepositoryResult<Unit> =
        RepositoryResult.Error(RepositoryError.Unknown(ErrorCopyKey.UNEXPECTED))

    /** *Stop sharing* the folder [realmId] this account owns (`stopSharingRealm`, §6.2). Owner-only. */
    suspend fun stopSharing(realmId: String): RepositoryResult<Unit> =
        RepositoryResult.Error(RepositoryError.Unknown(ErrorCopyKey.UNEXPECTED))

    /** Undo a *Stop sharing* during its hold (`undoStopSharingRealm`, §6.2). */
    suspend fun undoStopSharing(realmId: String): RepositoryResult<Unit> =
        RepositoryResult.Error(RepositoryError.Unknown(ErrorCopyKey.UNEXPECTED))

    /**
     * The folders this account stopped sharing (`getRealmStops`, §6.2). ⚠ An error, never an empty list, when Control
     * cannot answer: "nothing stopped" would offer *Stop sharing* again on a folder that is already stopped.
     */
    suspend fun stoppedShares(): RepositoryResult<List<StoppedShareModel>> = RepositoryResult.Success(emptyList())

    /**
     * The folders shared with this member that are ending, or gone, because their owner closed their account
     * (`getShareAvailability`, `shared-realm-lifecycle.md` §7.2), by realm id. A folder not listed is as it was.
     * ⚠ An error when Control cannot answer (an older one has no such op): the screen then shows no end date, as
     * before, and never reads that as "nothing is ending".
     */
    suspend fun shareAvailability(): RepositoryResult<Map<String, ShareAvailabilityModel>> =
        RepositoryResult.Success(emptyMap())

    /**
     * *Remove from this device* for a folder that is no longer available (`removeUnavailableShare`, §7.2). Deletes this
     * device's copy; Control refuses it for a folder that is still available.
     */
    suspend fun removeUnavailableShare(realmId: String): RepositoryResult<Unit> =
        RepositoryResult.Error(RepositoryError.Unknown(ErrorCopyKey.UNEXPECTED))
}

/**
 * A folder shared with this member whose owner closed their account (`ShareAvailability`, §7.2). [erasesAt] is set
 * from a closure record Control verified; [unavailable] is the relay's word that the folder is gone, on which the app
 * only *offers* to remove its copy.
 */
data class ShareAvailabilityModel(
    val realmId: String,
    val erasesAt: Long?,
    val unavailable: Boolean,
)

/** A folder this account stopped sharing (`RealmStop`, `shared-realm-lifecycle.md` §6.2). */
data class StoppedShareModel(
    val realmId: String,
    /** When the relay erases the folder's copy unless the stop is undone, by the relay's clock. `0` when unknown. */
    val erasesAt: Long,
    /** One of `RealmStop.State`. */
    val state: String,
) {
    /** The share is ended: everything but a completed undo. */
    val isStopped: Boolean get() = state != org.tenshu.identity.RealmStop.State.CANCELLED

    /** The hold ran out and the relay erased the folder's copy: nothing is left to undo (SL-8's D5). */
    val isErased: Boolean
        get() = state == org.tenshu.identity.RealmStop.State.ERASED || state == org.tenshu.identity.RealmStop.State.RELEASED

    /** Undo is still possible. */
    val canUndo: Boolean get() = state == org.tenshu.identity.RealmStop.State.HOLDING

    /** An undo is waiting for the relay (offline) or for the folder to be re-keyed. */
    val undoPending: Boolean
        get() = state == org.tenshu.identity.RealmStop.State.CANCELLING || state == org.tenshu.identity.RealmStop.State.RESTORING
}

/**
 * A grant still awaiting its member's acceptance (an `AwaitedAcceptance` row, RO D7). [granteeFingerprint]
 * is the contact it went to — how *Manage access* names the row.
 */
data class InvitationModel(
    val memberId: String,
    val granteeFingerprint: String,
)

/**
 * Data-layer projection of a [org.tenshu.identity.PendingGrant] row (GR-6) — a grant
 * the inbound poll discovered but the user hasn't accepted. [grantorFingerprint] is
 * the only identity the card needs (the grantor's petname is resolved from contacts);
 * the sealed blob stays in the proxy.
 */
data class PendingGrantModel(
    val grantorFingerprint: String,
    val discoveredAt: Long,
)

/**
 * Data-layer projection of a `Member` row (`identity-service` GR-1). [memberId]
 * is `hash(memberAuthorityPub)`; [contactFingerprint] is the member's A13 (empty
 * when not shared as a contact) and is how a member row dedupes against a
 * completed invite (D7).
 */
data class MemberModel(
    val memberId: String,
    val displayName: String,
    val contactFingerprint: String,
    val role: String,
) {
    val isOwner: Boolean get() = role == Member.Role.OWNER
}

class TenshuMembershipRepository(
    private val client: TenshuClient,
) : MembershipRepository {

    override suspend fun grant(
        realmId: String,
        personId: String,
        label: String,
    ): RepositoryResult<Unit> =
        client.syncService.grantSharedRealmMembership(realmId, personId, label).fold(
            onSuccess = { RepositoryResult.Success(Unit) },
            onFailure = { error -> RepositoryResult.Error(RepositoryError.Unknown(error.errorCopyKey())) },
        )

    override suspend fun accept(grantorFingerprint: String): RepositoryResult<String> =
        client.syncService.acceptSharedRealmGrant(grantorFingerprint).fold(
            onSuccess = { realmId -> RepositoryResult.Success(realmId.get()) },
            onFailure = { error -> RepositoryResult.Error(RepositoryError.Unknown(error.errorCopyKey())) },
        )

    override suspend fun members(realmId: String): RepositoryResult<List<MemberModel>> =
        client.identityService.getRealmMembers(realmId).fold(
            onSuccess = { members ->
                RepositoryResult.Success(
                    (members?.toList() ?: emptyList()).map { entity ->
                        MemberModel(
                            memberId = entity.memberId.get(),
                            displayName = entity.displayName.get(),
                            contactFingerprint = entity.contactFingerprint.get(),
                            role = entity.role.get(),
                        )
                    }
                )
            },
            onFailure = { error -> RepositoryResult.Error(RepositoryError.Unknown(error.errorCopyKey())) },
        )

    override suspend fun invitations(realmId: String): RepositoryResult<List<InvitationModel>> =
        client.identityService.getRealmInvitations(realmId).fold(
            onSuccess = { rows ->
                RepositoryResult.Success(
                    (rows?.toList() ?: emptyList()).map { row ->
                        InvitationModel(memberId = row.memberId.get(), granteeFingerprint = row.granteeFingerprint.get())
                    },
                )
            },
            onFailure = { error -> RepositoryResult.Error(RepositoryError.Unknown(error.errorCopyKey())) },
        )

    override suspend fun realmsAwaitingAccount(): RepositoryResult<Set<String>> =
        client.identityService.getPendingAcceptances().fold(
            onSuccess = { rows ->
                RepositoryResult.Success(
                    (rows?.toList() ?: emptyList()).filter { it.needsAccount.get() }.map { it.realmId.get() }.toSet(),
                )
            },
            onFailure = { error -> RepositoryResult.Error(RepositoryError.Unknown(error.errorCopyKey())) },
        )

    override suspend fun remove(realmId: String, memberId: String): RepositoryResult<Unit> =
        client.syncService.removeSharedRealmMember(realmId, memberId).fold(
            onSuccess = { RepositoryResult.Success(Unit) },
            onFailure = { error -> RepositoryResult.Error(RepositoryError.Unknown(error.errorCopyKey())) },
        )

    override suspend fun pollPendingGrants(): RepositoryResult<List<PendingGrantModel>> =
        client.syncService.pollPendingGrants().fold(
            onSuccess = { pending ->
                RepositoryResult.Success(
                    (pending?.toList() ?: emptyList()).map { entity ->
                        PendingGrantModel(
                            grantorFingerprint = entity.grantorFingerprint.get(),
                            discoveredAt = entity.discoveredAt.toEpochMilliseconds(),
                        )
                    }
                )
            },
            onFailure = { error -> RepositoryResult.Error(RepositoryError.Unknown(error.errorCopyKey())) },
        )

    override suspend fun endedShares(): RepositoryResult<List<EndedShareModel>> =
        when (val result = client.identityService.getEndedShares()) {
            is TResult.Success -> RepositoryResult.Success(
                result.value?.toList().orEmpty().map {
                    EndedShareModel(
                        realmId = it.realmId.get(),
                        name = it.name.get().ifEmpty { null },
                        cleanedUp = it.cleanedUp.get(),
                        reason = it.reason.get(),
                    )
                },
            )
            // ⚠ Also an older Control with no such operation: it has not ended anything.
            else -> RepositoryResult.Error(RepositoryError.Unknown(ErrorCopyKey.UNEXPECTED))
        }

    override suspend fun dismissEndedShare(realmId: String): RepositoryResult<Unit> =
        when (client.identityService.dismissEndedShare(realmId)) {
            is TResult.Success -> RepositoryResult.Success(Unit)
            else -> RepositoryResult.Error(RepositoryError.Unknown(ErrorCopyKey.UNEXPECTED))
        }

    override suspend fun leave(realmId: String): RepositoryResult<Unit> =
        client.syncService.leaveSharedRealm(realmId).fold(
            onSuccess = { RepositoryResult.Success(Unit) },
            onFailure = { error -> RepositoryResult.Error(RepositoryError.Unknown(error.errorCopyKey())) },
        )

    override suspend fun stopSharing(realmId: String): RepositoryResult<Unit> =
        client.syncService.stopSharingRealm(realmId).fold(
            onSuccess = { RepositoryResult.Success(Unit) },
            onFailure = { error -> RepositoryResult.Error(RepositoryError.Unknown(error.errorCopyKey())) },
        )

    override suspend fun undoStopSharing(realmId: String): RepositoryResult<Unit> =
        client.syncService.undoStopSharingRealm(realmId).fold(
            onSuccess = { RepositoryResult.Success(Unit) },
            onFailure = { error -> RepositoryResult.Error(RepositoryError.Unknown(error.errorCopyKey())) },
        )

    override suspend fun stoppedShares(): RepositoryResult<List<StoppedShareModel>> =
        when (val result = client.identityService.getRealmStops()) {
            is TResult.Success -> RepositoryResult.Success(
                result.value?.toList().orEmpty().map {
                    StoppedShareModel(
                        realmId = it.realmId.get(),
                        erasesAt = it.erasesAt.toEpochMilliseconds(),
                        state = it.state.get(),
                    )
                },
            )
            // ⚠ Also an older Control with no such operation: unknown, never "nothing stopped".
            else -> RepositoryResult.Error(RepositoryError.Unknown(ErrorCopyKey.UNEXPECTED))
        }

    override suspend fun shareAvailability(): RepositoryResult<Map<String, ShareAvailabilityModel>> =
        when (val result = client.syncService.getShareAvailability()) {
            is TResult.Success -> RepositoryResult.Success(
                result.value?.toList().orEmpty().associate {
                    it.realmId.get() to ShareAvailabilityModel(
                        realmId = it.realmId.get(),
                        erasesAt = it.erasesAt.toEpochMilliseconds().takeIf { at -> at > 0L },
                        unavailable = it.unavailable.get(),
                    )
                },
            )
            // ⚠ Also an older Control with no such operation: unknown, so no notice.
            else -> RepositoryResult.Error(RepositoryError.Unknown(ErrorCopyKey.UNEXPECTED))
        }

    override suspend fun removeUnavailableShare(realmId: String): RepositoryResult<Unit> =
        client.syncService.removeUnavailableShare(realmId).fold(
            onSuccess = { RepositoryResult.Success(Unit) },
            onFailure = { error -> RepositoryResult.Error(RepositoryError.Unknown(error.errorCopyKey())) },
        )

    override suspend fun declinePendingGrant(grantorFingerprint: String): RepositoryResult<Unit> =
        client.syncService.declinePendingGrant(grantorFingerprint).fold(
            onSuccess = { RepositoryResult.Success(Unit) },
            onFailure = { error -> RepositoryResult.Error(RepositoryError.Unknown(error.errorCopyKey())) },
        )

}
