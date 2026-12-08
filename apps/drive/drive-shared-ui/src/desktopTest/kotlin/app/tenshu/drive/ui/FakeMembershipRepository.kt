package app.tenshu.drive.ui

import app.tenshu.error.ErrorCopyKey

import app.tenshu.drive.data.EndedShareModel
import app.tenshu.drive.data.InvitationModel
import app.tenshu.drive.data.MemberModel
import app.tenshu.drive.data.MembershipRepository
import app.tenshu.drive.data.PendingGrantModel
import app.tenshu.drive.data.RepositoryError
import app.tenshu.drive.data.RepositoryResult
import kotlinx.coroutines.CompletableDeferred

/**
 * Scriptable [MembershipRepository] double for the GR-4/GR-6 ViewModel tests.
 * Grant / accept / remove / poll / decline results are settable; calls are
 * recorded. [membersResult] backs the *Manage access* Members section per realm id.
 */
internal class FakeMembershipRepository(
    var grantResult: RepositoryResult<Unit> = RepositoryResult.Success(Unit),
    var acceptResult: RepositoryResult<String> = RepositoryResult.Success("realm-joined"),
    var membersResult: RepositoryResult<List<MemberModel>> = RepositoryResult.Success(emptyList()),
    var removeResult: RepositoryResult<Unit> = RepositoryResult.Success(Unit),
    var pollResult: RepositoryResult<List<PendingGrantModel>> = RepositoryResult.Success(emptyList()),
    var declineResult: RepositoryResult<Unit> = RepositoryResult.Success(Unit),
    var awaitingAccount: Set<String> = emptySet(),
    var endedResult: RepositoryResult<List<EndedShareModel>> = RepositoryResult.Success(emptyList()),
) : MembershipRepository {

    val dismissedEndedShares = mutableListOf<String>()

    override suspend fun endedShares(): RepositoryResult<List<EndedShareModel>> = endedResult

    override suspend fun dismissEndedShare(realmId: String): RepositoryResult<Unit> {
        dismissedEndedShares += realmId
        endedResult = RepositoryResult.Success(emptyList())
        return RepositoryResult.Success(Unit)
    }

    override suspend fun realmsAwaitingAccount(): RepositoryResult<Set<String>> = RepositoryResult.Success(awaitingAccount)

    /** SL-7: what `getShareAvailability` answers; an error is an older Control. */
    var availabilityResult: RepositoryResult<Map<String, app.tenshu.drive.data.ShareAvailabilityModel>> =
        RepositoryResult.Success(emptyMap())
    val removedUnavailable = mutableListOf<String>()

    override suspend fun shareAvailability() = availabilityResult

    override suspend fun removeUnavailableShare(realmId: String): RepositoryResult<Unit> {
        removedUnavailable += realmId
        return RepositoryResult.Success(Unit)
    }

    data class GrantCall(val realmId: String, val personId: String, val label: String)
    data class RemoveCall(val realmId: String, val memberId: String)

    val grantCalls = mutableListOf<GrantCall>()
    val acceptCalls = mutableListOf<String>()
    val membersCalls = mutableListOf<String>()
    val removeCalls = mutableListOf<RemoveCall>()
    var pollCount = 0
    val declineCalls = mutableListOf<String>()

    override suspend fun grant(
        realmId: String,
        personId: String,
        label: String,
    ): RepositoryResult<Unit> {
        grantCalls += GrantCall(realmId, personId, label)
        return grantResult
    }

    override suspend fun accept(grantorFingerprint: String): RepositoryResult<String> {
        acceptCalls += grantorFingerprint
        return acceptResult
    }

    override suspend fun members(realmId: String): RepositoryResult<List<MemberModel>> {
        membersCalls += realmId
        val snapshot = membersResult
        holdMembersRead?.await()
        return snapshot
    }

    /** When set, a [members] read takes its answer and then waits here, as a slow reply does. */
    var holdMembersRead: CompletableDeferred<Unit>? = null

    var invitationsResult: RepositoryResult<List<InvitationModel>> = RepositoryResult.Success(emptyList())

    var stoppedResult: RepositoryResult<List<app.tenshu.drive.data.StoppedShareModel>> = RepositoryResult.Success(emptyList())

    override suspend fun stoppedShares(): RepositoryResult<List<app.tenshu.drive.data.StoppedShareModel>> = stoppedResult

    override suspend fun invitations(realmId: String): RepositoryResult<List<InvitationModel>> = invitationsResult

    override suspend fun remove(realmId: String, memberId: String): RepositoryResult<Unit> {
        removeCalls += RemoveCall(realmId, memberId)
        return removeResult
    }

    override suspend fun pollPendingGrants(): RepositoryResult<List<PendingGrantModel>> {
        pollCount++
        return pollResult
    }

    override suspend fun declinePendingGrant(grantorFingerprint: String): RepositoryResult<Unit> {
        declineCalls += grantorFingerprint
        return declineResult
    }

    companion object {
        fun error(key: ErrorCopyKey = ErrorCopyKey.UNEXPECTED) = RepositoryResult.Error(RepositoryError.Unknown(key))
    }
}
