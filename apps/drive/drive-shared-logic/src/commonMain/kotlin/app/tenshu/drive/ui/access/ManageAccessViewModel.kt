package app.tenshu.drive.ui.access

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tenshu.drive.data.ContactInviteModel
import app.tenshu.drive.data.ContactsRepository
import app.tenshu.drive.data.FilesRepository
import app.tenshu.drive.data.MemberModel
import app.tenshu.drive.data.MembershipRepository
import app.tenshu.drive.data.RepositoryResult
import app.tenshu.drive.data.copyKey
import app.tenshu.drive.domain.StorageGate
import app.tenshu.drive.domain.StorageGateDecision
import app.tenshu.ingest.backup.StorageStatusModel
import org.tenshu.contact.ContactInvite
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * ViewModel for [ManageAccessScreen] (`docs/proposals/drive-manage-access-ux.md`
 * §10, row semantics from §2.1). Projects the folder's invite rows (the
 * `ContactInvite` relation filtered by `intentKind == SHARE_FOLDER &&
 * intentLabel == <folder name>` — the documented v1 approximation) and drives
 * *Revoke* + the *Invite someone* / completion-prompt host flags.
 *
 * **GR-4:** when the folder backs a shared realm I own, the list also carries
 * cross-user [ManageAccessUiState.members] (`getRealmMembers`) and a
 * grant-to-contact action (`grantSharedRealmMembership`). Per **D7**, a
 * `COMPLETED` invite whose contact is now a realm member is dropped from the
 * invite rows (the member row — keyed off the realm, not the fragile label —
 * supersedes it).
 *
 * **One Share entry (§11):** this screen is the folder's only sharing surface. A
 * folder that does not back a shared realm yet is shared on the first add —
 * granting a contact or inviting someone runs [FilesRepository.shareFolder] first
 * ([ensureSharedRealm]) — so there is no separate "share the folder" step to forget.
 */
class ManageAccessViewModel(
    private val filesRepository: FilesRepository,
    private val contactsRepository: ContactsRepository,
    private val membershipRepository: MembershipRepository,
    private val folderPath: String,
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        ManageAccessUiState(
            folderPath = folderPath,
            folderName = folderPath.substringAfterLast("/").ifEmpty { folderPath },
        )
    )
    val uiState: StateFlow<ManageAccessUiState> get() = _uiState

    /** Last-seen REDEEMED ids, to detect a fresh arrival for the §5.2 advance. */
    private var redeemedIds: Set<String> = emptySet()

    /** Invites already `COMPLETED` when the screen last looked (D5). */
    private var completedIds: Set<String> = emptySet()

    /** Raw label-filtered invites + members, recombined into the displayed list (D7). */
    private var visibleInvites: List<ContactInviteModel> = emptyList()
    private var members: List<MemberModel> = emptyList()

    // Tier-1 storage signal (storage-capacity-gating.md §2): sharing a folder creates
    // synced content, so the first add is gated exactly like the old *Share* row was.
    private val storageStatus: StateFlow<StorageStatusModel?> =
        filesRepository.storageStatus()
            .catch { emit(null) }
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Serialises [ensureSharedRealm] so a double tap can never mint two realms. */
    private val shareMutex = Mutex()

    // ⚠ Above [realmLookup]: on iOS `viewModelScope` is `Main.immediate`, so that `async` runs up to
    // its first suspension during construction, and an initializer below it would overwrite this.
    private var acceptanceWatch: Job? = null

    /**
     * The people whose photos [ManageAccessUiState.contactPhotos] holds; `null` until a read succeeds. ⚠ Above
     * [realmLookup] for the same `Main.immediate` reason as [acceptanceWatch].
     */
    private var photosFor: Set<String>? = null

    /** One roster read at a time, so an older reply can never overwrite a newer one. */
    private val rosterLock = Mutex()

    /** One contacts read at a time, for the same reason as [rosterLock]. */
    private val contactsLock = Mutex()

    /** One photo read at a time, for the same reason as [rosterLock]. */
    private val photoLock = Mutex()

    /**
     * Whether this folder already backs a realm I own (see [lookUpRealm]).
     * [ensureSharedRealm] awaits it, so an add tapped before the lookup lands
     * cannot share the folder a second time.
     */
    private val realmLookup: Deferred<app.tenshu.error.ErrorCopyKey?> = viewModelScope.async { lookUpRealm() }

    /**
     * Match this folder against my `sharedFolders()` rows; on a hit, capture the
     * realm and load its roster. Returns `null` once the question is answered, or
     * the failure's message — a failed read must never be taken as "not shared":
     * sharing on that basis would mint a second realm for an already-shared folder.
     */
    private suspend fun lookUpRealm(): app.tenshu.error.ErrorCopyKey? {
        val result = filesRepository.sharedFolders()
        if (result is RepositoryResult.Error) return result.error.copyKey()
        if (result is RepositoryResult.Success) {
            val match = result.value.firstOrNull { folder ->
                val path = if (folder.parentPath == "/") {
                    "/${folder.name}"
                } else {
                    "${folder.parentPath}/${folder.name}"
                }
                path == folderPath
            }
            if (match != null) {
                _uiState.update {
                    it.copy(backsSharedRealm = true, sharedRealmId = match.sharedRealmId)
                }
                refreshStopped()
                loadMembers()
            }
        }
        return null
    }

    init {
        viewModelScope.launch {
            contactsRepository.contactInvites()
                .catch { /* keep last-known rows */ }
                .collect { invites ->
                    val name = _uiState.value.folderName
                    visibleInvites = invites.filter { row ->
                        row.intentKind == ContactInvite.IntentKind.SHARE_FOLDER &&
                            row.intentLabel == name &&
                            row.status in VISIBLE_STATUSES
                    }
                    val nowRedeemed = visibleInvites
                        .filter { it.status == ContactInvite.Status.REDEEMED }
                        .map { it.inviteId }
                        .toSet()
                    // §5.2 in-person case: a redemption arriving while the
                    // invite-link sheet is open (QR on screen) advances
                    // directly into the completion prompt with its SAS panel.
                    val fresh = (nowRedeemed - redeemedIds).firstOrNull()
                    redeemedIds = nowRedeemed
                    // SL-8's D5: a handshake that completes while the screen is open makes its contact grantable; read
                    // them again, or *Grant access* would not offer the person just connected.
                    val nowCompleted = visibleInvites.filter { it.status == ContactInvite.Status.COMPLETED }.map { it.inviteId }.toSet()
                    if ((nowCompleted - completedIds).isNotEmpty()) loadGrantableContacts()
                    completedIds = nowCompleted
                    _uiState.update {
                        if (it.showInviteSheet && fresh != null) {
                            it.copy(
                                invites = displayedInvites(),
                                showInviteSheet = false,
                                promptInviteId = fresh,
                            )
                        } else {
                            it.copy(invites = displayedInvites())
                        }
                    }
                }
        }
        // Contacts are offered whether or not the folder is shared yet: granting one
        // is what shares it (§11).
        loadGrantableContacts()
    }

    /**
     * *Invite someone*: share the folder first if it isn't yet, then open the link
     * sheet. The invite only connects two people; the deferred grant offer that
     * follows the handshake (`SharedScreenViewModel.recomputeGrantOffers`) needs an
     * owned realm to offer, so without this an invite on an unshared folder never
     * led anywhere.
     */
    fun onInviteSomeoneClicked() {
        if (_uiState.value.sharing) return
        viewModelScope.launch {
            ensureSharedRealm() ?: return@launch
            _uiState.update { it.copy(showInviteSheet = true) }
        }
    }

    fun onStorageGateDismissed() {
        _uiState.update { it.copy(storageGateBlock = null) }
    }

    /**
     * The realm this folder backs, sharing the folder into a fresh one first if it
     * backs none. `null` when the storage gate blocked it ([ManageAccessUiState.storageGateBlock]
     * is raised) or sharing failed ([ManageAccessUiState.shareError]).
     */
    private suspend fun ensureSharedRealm(): String? {
        val openingFailure = realmLookup.await()
        return shareMutex.withLock {
            _uiState.value.sharedRealmId?.let { return@withLock it }
            // The opening lookup failed: ask again rather than guess "not shared".
            if (openingFailure != null) {
                lookUpRealm()?.let { failure ->
                    _uiState.update { it.copy(shareError = failure) }
                    return@withLock null
                }
            }
            _uiState.value.sharedRealmId?.let { return@withLock it }
            val decision = StorageGate.evaluate(storageStatus.value)
            if (decision != StorageGateDecision.Allow) {
                _uiState.update { it.copy(storageGateBlock = decision) }
                return@withLock null
            }
            _uiState.update { it.copy(sharing = true, shareError = null) }
            when (val result = filesRepository.shareFolder(folderPath)) {
                is RepositoryResult.Success -> {
                    val realmId = result.value.sharedRealmId
                    _uiState.update {
                        it.copy(sharing = false, backsSharedRealm = true, sharedRealmId = realmId)
                    }
                    realmId
                }
                is RepositoryResult.Error -> {
                    // ⚠ The catalogue's words, never the error object turned to a string: that showed users
                    // "Unknown(copyKey=…)" (SL-8's D1).
                    _uiState.update { it.copy(sharing = false, shareError = result.error.copyKey()) }
                    null
                }
            }
        }
    }

    fun onInviteSheetDismissed() {
        _uiState.update { it.copy(showInviteSheet = false) }
    }

    /** A `PENDING` row's *Revoke* affordance → `RevokeContactInvite`. */
    fun onRevokeInviteClicked(inviteId: String) {
        viewModelScope.launch {
            contactsRepository.revokeInvite(inviteId)
        }
    }

    /** An *Awaiting your confirmation* (`REDEEMED`) row opens the §2.3 prompt. */
    fun onInviteRowClicked(inviteId: String) {
        val row = _uiState.value.invites.firstOrNull { it.inviteId == inviteId } ?: return
        if (row.status == ContactInvite.Status.REDEEMED) {
            _uiState.update { it.copy(promptInviteId = inviteId) }
        }
    }

    fun onPromptDismissed() {
        _uiState.update { it.copy(promptInviteId = null) }
    }

    /** GR-4: open the contact picker to grant an existing contact realm access. */
    fun onGrantAccessClicked() {
        _uiState.update { it.copy(showGrantPicker = true, grantError = null) }
        // The picker's people are read only now: up to 256 KiB a photo is not held for a list nobody has opened.
        viewModelScope.launch { refreshPhotos() }
    }

    fun onGrantPickerDismissed() {
        _uiState.update { it.copy(showGrantPicker = false) }
    }

    /**
     * GR-4: grant [personId] membership of the folder's realm, sharing the folder
     * first if it backs no realm yet (§11). Owner-only and same-session (the realm
     * master key is in-memory) — a failure surfaces in
     * [ManageAccessUiState.grantError] and keeps the picker open to retry.
     */
    fun onGrantToContact(personId: String) {
        if (_uiState.value.grantInProgress) return
        val label = _uiState.value.grantableContacts
            .firstOrNull { it.personId == personId }?.displayName.orEmpty()
        _uiState.update { it.copy(grantInProgress = true, grantError = null) }
        viewModelScope.launch {
            val realmId = ensureSharedRealm()
            if (realmId == null) {
                // Storage-gated (the dialog is up) or the share failed (its message
                // is shown in the picker, where the user is looking).
                _uiState.update {
                    it.copy(grantInProgress = false, grantError = it.shareError)
                }
                return@launch
            }
            when (val result = membershipRepository.grant(realmId, personId, label)) {
                is RepositoryResult.Success -> {
                    _uiState.update { it.copy(grantInProgress = false, showGrantPicker = false) }
                    loadMembers()
                }
                is RepositoryResult.Error ->
                    _uiState.update {
                        it.copy(grantInProgress = false, grantError = result.error.copyKey())
                    }
            }
        }
    }

    /**
     * GR-6: remove member [memberId] from the realm (`removeSharedRealmMember`).
     * Owner-only; durable across sessions. The row shows progress; on success the
     * roster reloads, on failure [ManageAccessUiState.removeError] surfaces it.
     */
    fun onRemoveMember(memberId: String) {
        val realmId = _uiState.value.sharedRealmId ?: return
        if (_uiState.value.removingMemberId != null) return
        _uiState.update { it.copy(removingMemberId = memberId, removeError = null) }
        viewModelScope.launch {
            when (val result = membershipRepository.remove(realmId, memberId)) {
                is RepositoryResult.Success -> {
                    _uiState.update { it.copy(removingMemberId = null) }
                    loadMembers()
                }
                is RepositoryResult.Error ->
                    _uiState.update {
                        it.copy(removingMemberId = null, removeError = result.error.copyKey())
                    }
            }
        }
    }

    /**
     * *Remove* on a member or invited row: ask first. The confirmation has to say what removal does
     * **not** do, which is reach the copies already on that person's devices.
     */
    fun onRemoveMemberRequested(memberId: String) {
        val state = _uiState.value
        if (state.removingMemberId != null) return
        val member = state.members.firstOrNull { it.memberId == memberId }
        val invitation = state.invited.firstOrNull { it.memberId == memberId }
        val fingerprint = member?.contactFingerprint ?: invitation?.granteeFingerprint ?: return
        val name = member?.displayName?.ifEmpty { null } ?: state.contactNames[fingerprint].orEmpty()
        _uiState.update {
            it.copy(pendingRemoval = PendingMemberRemoval(memberId, name, hasAccepted = member != null))
        }
    }

    fun onRemoveMemberConfirmed() {
        val pending = _uiState.value.pendingRemoval ?: return
        _uiState.update { it.copy(pendingRemoval = null) }
        onRemoveMember(pending.memberId)
    }

    // ---- *Stop sharing* (`shared-realm-lifecycle.md` §6.2) --------------------------------------------------------

    /** *Stop sharing*: ask first, naming how many people lose access. */
    fun onStopSharingRequested() {
        val state = _uiState.value
        if (state.sharedRealmId == null || state.stopInProgress || state.stopped?.isStopped == true) return
        _uiState.update { it.copy(confirmStopSharing = true, stopError = null) }
    }

    fun onStopSharingDismissed() {
        _uiState.update { it.copy(confirmStopSharing = false) }
    }

    fun onStopSharingConfirmed() {
        val realmId = _uiState.value.sharedRealmId ?: return
        if (_uiState.value.stopInProgress) return
        _uiState.update { it.copy(confirmStopSharing = false, stopInProgress = true, stopError = null) }
        viewModelScope.launch {
            val result = membershipRepository.stopSharing(realmId)
            _uiState.update {
                it.copy(stopInProgress = false, stopError = (result as? RepositoryResult.Error)?.error?.copyKey())
            }
            refreshStopped()
        }
    }

    /** *Undo* on a stopped folder. Offline it stays queued, and the row says so. */
    fun onUndoStopSharingClicked() {
        val realmId = _uiState.value.sharedRealmId ?: return
        if (_uiState.value.stopInProgress) return
        _uiState.update { it.copy(stopInProgress = true, stopError = null) }
        viewModelScope.launch {
            val result = membershipRepository.undoStopSharing(realmId)
            _uiState.update {
                it.copy(stopInProgress = false, stopError = (result as? RepositoryResult.Error)?.error?.copyKey())
            }
            refreshStopped()
            refreshRoster()
        }
    }

    /** ⚠ An unreadable answer keeps the last one: "not stopped" would offer *Stop sharing* on a stopped folder. */
    private suspend fun refreshStopped() {
        val realmId = _uiState.value.sharedRealmId ?: return
        val result = membershipRepository.stoppedShares() as? RepositoryResult.Success ?: return
        val stop = result.value.firstOrNull { it.realmId == realmId }?.takeIf { it.isStopped }
        if (stop != null && stop.isErased) {
            // SL-8's D5: past the hold the share is gone, and "Sharing stopped … Undo" would offer what nothing can do.
            // The folder is simply not shared any more; sharing it again makes a new share. ⚠ Under the roster's lock: a
            // roster read already under way would otherwise write the erased realm's people back after this.
            rosterLock.withLock {
                _uiState.update {
                    it.copy(stopped = null, backsSharedRealm = false, sharedRealmId = null, members = emptyList(), invited = emptyList())
                }
                members = emptyList()
            }
            return
        }
        _uiState.update { it.copy(stopped = stop) }
    }

    /** For a host with no `ViewModelStore` (SwiftUI), whose screen leaves without clearing this. */
    fun stopWatchingForAcceptance() {
        acceptanceWatch?.cancel()
    }

    fun onRemoveMemberDismissed() {
        _uiState.update { it.copy(pendingRemoval = null) }
    }

    private fun loadMembers() {
        viewModelScope.launch {
            refreshRoster()
            watchForAcceptance()
        }
    }

    /**
     * SL-8's D5: re-read the roster (a member who left is removed on the owner's poll, which [refreshRoster] runs), the
     * stop's state (an erasure at the end of the hold) and the grantable contacts every [SCREEN_RECHECK_MS], Control's own
     * grant-poll cadence, for as long as the caller runs: the screen calls it while it is shown (`LaunchedEffect`, SwiftUI
     * `.task`), so it stops with the screen. Nothing pushes these changes.
     */
    suspend fun watchWhileShown() {
        while (true) {
            delay(SCREEN_RECHECK_MS)
            if (_uiState.value.sharedRealmId != null) {
                refreshRoster()
                refreshStopped()
            }
            loadGrantableContactsNow()
            // A photo set, replaced or cleared on a card that is already shown (by the user, or by sync) changes no
            // set of people, so only this re-read finds it.
            refreshPhotos(force = true)
        }
    }

    private suspend fun refreshRoster() {
        refreshRosterNow()
        refreshPhotos()
    }

    private suspend fun refreshRosterNow() = rosterLock.withLock {
        val realmId = _uiState.value.sharedRealmId ?: return@withLock
        // RO D7: a member appears once an owner device picks up their acceptance — poll first, so an
        // acceptance that arrived since the last poll moves its row from "invited" to the members now.
        // Best-effort: a failed poll still shows the last-known state.
        membershipRepository.pollPendingGrants()
        val result = membershipRepository.members(realmId)
        if (result is RepositoryResult.Success) {
            members = result.value.filterNot { it.isOwner }
            _uiState.update { it.copy(members = members, invites = displayedInvites()) }
        }
        val invitations = membershipRepository.invitations(realmId)
        if (invitations is RepositoryResult.Success) {
            val memberIds = members.map { it.memberId }.toSet()
            _uiState.update { it.copy(invited = invitations.value.filterNot { inv -> inv.memberId in memberIds }) }
            _uiState.update { it.copy(invites = displayedInvites()) }
        }
    }

    /**
     * While someone is invited, keep asking, because nothing tells an open screen they accepted.
     * Bounded, since each pass is a relay poll: reopening the screen or granting again starts a new
     * window.
     */
    private fun watchForAcceptance() {
        if (_uiState.value.invited.isEmpty() || acceptanceWatch?.isActive == true) return
        acceptanceWatch = viewModelScope.launch {
            repeat(ACCEPTANCE_RECHECKS) {
                delay(ACCEPTANCE_RECHECK_MS)
                refreshRoster()
                if (_uiState.value.invited.isEmpty()) return@launch
            }
        }
    }

    private fun loadGrantableContacts() {
        viewModelScope.launch { loadGrantableContactsNow() }
    }

    private suspend fun loadGrantableContactsNow() {
        contactsLock.withLock {
            val result = contactsRepository.connectedContacts()
            if (result is RepositoryResult.Success) {
                _uiState.update {
                    it.copy(
                        grantableContacts = result.value.filter { c -> c.grantable },
                        // Every key of a contact, so a member who joined with a merged-in contact's second key is
                        // still named (and drawn) as that contact.
                        contactNames = result.value.flatMap { c -> c.keys.map { key -> key to c.displayName } }.toMap(),
                        contactPersonIds = result.value.flatMap { c -> c.keys.map { key -> key to c.personId } }.toMap(),
                    )
                }
            }
        }
        refreshPhotos()
    }

    /**
     * Read the photos of the people this screen shows from the user's own Contacts cards (§10.4): members and invitees
     * always, the grant picker's contacts only while it is open. Without [force], only when that set of people changed;
     * the recheck passes [force], so a changed photo shows within [SCREEN_RECHECK_MS].
     *
     * A photo that reads back the same keeps its old array, so an unchanged re-read changes no state: nothing
     * recomposes and nothing re-decodes. ⚠ A failed read is not remembered as "no photos"; the next one tries again.
     */
    private suspend fun refreshPhotos(force: Boolean = false) = photoLock.withLock {
        val wanted = peopleToDraw(_uiState.value)
        if (!force && wanted == photosFor) return@withLock
        val result = contactsRepository.contactPhotos(wanted)
        if (result is RepositoryResult.Success) {
            photosFor = wanted
            _uiState.update { state ->
                val merged = result.value.mapValues { (personId, bytes) ->
                    state.contactPhotos[personId]?.takeIf { it.contentEquals(bytes) } ?: bytes
                }
                if (merged == state.contactPhotos) {
                    state
                } else {
                    state.copy(contactPhotos = merged, contactPhotosVersion = state.contactPhotosVersion + 1)
                }
            }
        }
    }

    /** The `personId`s of everyone the screen draws now (see [refreshPhotos]). */
    private fun peopleToDraw(state: ManageAccessUiState): Set<String> {
        val keys = state.members.map { it.contactFingerprint } + state.invited.map { it.granteeFingerprint }
        val shown = keys.mapNotNull { state.contactPersonIds[it] }
        val picker = if (state.showGrantPicker) state.grantableContacts.map { it.personId } else emptyList()
        return (shown + picker).toSet()
    }

    /**
     * D7: the displayed invite rows. A `COMPLETED` invite whose contact is now a
     * realm member is represented by that member row, so it's dropped to avoid a
     * double-listing; all other statuses (the handshake lifecycle) always show.
     */
    private fun displayedInvites(): List<ContactInviteModel> {
        val memberFingerprints = members
            .map { it.contactFingerprint }
            .filter { it.isNotEmpty() }
            .toSet()
        // SL-8's D6: an invitee who has not accepted yet has a row of their own too (`invited`), so their completed invite
        // is not listed beside it.
        val invitedFingerprints = _uiState.value.invited.map { it.granteeFingerprint }.filter { it.isNotEmpty() }.toSet()
        return visibleInvites.filterNot { invite ->
            invite.status == ContactInvite.Status.COMPLETED &&
                (invite.claimedFingerprint in memberFingerprints || invite.claimedFingerprint in invitedFingerprints)
        }
    }

    companion object {
        private const val ACCEPTANCE_RECHECK_MS = 5_000L

        /** How often an open screen re-reads its roster, stop state and contacts (D5). */
        const val SCREEN_RECHECK_MS = 30_000L
        private const val ACCEPTANCE_RECHECKS = 60

        /** §2.1 shows live lifecycle states; revoked/expired/rejected rows drop out. */
        private val VISIBLE_STATUSES = setOf(
            ContactInvite.Status.PENDING,
            ContactInvite.Status.REDEEMED,
            ContactInvite.Status.COMPLETED,
            ContactInvite.Status.COMPROMISED,
        )
    }
}
