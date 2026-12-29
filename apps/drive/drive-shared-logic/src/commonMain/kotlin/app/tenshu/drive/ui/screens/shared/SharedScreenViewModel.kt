package app.tenshu.drive.ui.screens.shared

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tenshu.drive.data.copyKey
import app.tenshu.drive.data.ContactInviteModel
import app.tenshu.drive.data.ContactsRepository
import app.tenshu.drive.data.EndedSharesMonitor
import app.tenshu.drive.data.FilesRepository
import app.tenshu.liststate.ListLoadPhase
import app.tenshu.liststate.ListLoadState
import app.tenshu.drive.data.MembershipRepository
import app.tenshu.drive.data.RepositoryError
import app.tenshu.drive.data.RepositoryResult
import app.tenshu.error.ErrorCopyKey
import app.tenshu.drive.data.ShareModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.tenshu.contact.AwaitInviteAck
import org.tenshu.contact.ContactInvite

/**
 * VM for the Drive Shared destination (`docs/file-sharing.md`
 * §6.1). *My shares* projects [FilesRepository.shares] (a reactive stream over
 * the realm-wide `FileService.shares` collection, revoked entries filtered
 * out). *Shared with me* lists inbound realm memberships.
 *
 * Revocation goes through [FilesRepository.revokeShareLink]; the local entity
 * flips `revoked = true` once the relay confirmed and the reactive `shares()` flow re-emits without
 * the row, so the UI reflects the change without a round-trip.
 *
 * Contact-handshake surfaces (`drive-manage-access-ux.md` §2.3/§3.2.4) also
 * live here: the `REDEEMED`-invite banner (tap → completion prompt) and the
 * invitee-side redemption resume — on init every `listPendingRedemptions` row
 * re-invokes `awaitInviteAck` and re-shows its waiting row.
 */
class SharedScreenViewModel(
    private val filesRepository: FilesRepository,
    private val contactsRepository: ContactsRepository,
    private val membershipRepository: MembershipRepository,
    /** Which folders ended, for the notice. App-scoped, so a viewer opened from here hears it too. */
    private val endedSharesMonitor: EndedSharesMonitor? = null,
) : ViewModel() {

    private val _uiState = MutableStateFlow(SharedScreenUiState())
    val uiState: StateFlow<SharedScreenUiState> get() = _uiState

    /** Ids of invites currently at `REDEEMED` — the banner's tap target. */
    private var redeemedInviteIds: List<String> = emptyList()

    /** Fingerprints of grantors with a discovered pending grant (GR-6). */
    private var pendingFingerprints: List<String> = emptyList()

    /** `COMPLETED` `SHARE_FOLDER` invites — the deferred grant offer's raw material. */
    private var completedFolderInvites: List<ContactInviteModel> = emptyList()

    /**
     * Offers the user said *Not now* to.
     *
     * ⚠⚠ **In-memory, and that is the honest cost of decoupling.** The chained offer needed
     * no dismissal state at all because it was modal and transient — declining it ended it.
     * A derived card has to be told to go away, and "go away" is not derivable from any
     * synced row, so it survives neither a restart nor a second device. Making it durable
     * needs a real decision (a device-scoped preference? a synced `GrantOfferDismissed`
     * row?) that this prototype deliberately does not take.
     *
     * The *granted* case needs none of this: granting makes the contact a member, and a
     * member is filtered out structurally.
     */
    private val dismissedOffers = mutableSetOf<String>()

    // ⚠ Above `init`: on iOS `viewModelScope` is `Main.immediate`, so the refresh there runs during
    // construction, and an initializer below it would overwrite this.
    private var folderNameWatch: Job? = null

    /** One placement change at a time, so each picks its name after the last one landed. */
    private val placementLock = Mutex()

    /** One *Shared with me* read at a time, so an older reply can never overwrite a newer one. */
    private val sharedWithMeLock = Mutex()

    init {
        loadGrantableContacts()
        pollPendingGrants()
        viewModelScope.launch {
            filesRepository.shares().collect { load ->
                _uiState.value = when (load) {
                    ListLoadState.Loading ->
                        _uiState.value.copy(mySharesLoad = ListLoadPhase.LOADING)
                    ListLoadState.Failed ->
                        _uiState.value.copy(mySharesLoad = ListLoadPhase.FAILED)
                    is ListLoadState.Loaded -> _uiState.value.copy(
                        myShares = load.items.map { it.toRow() },
                        mySharesLoad = ListLoadPhase.LOADED,
                    )
                }
            }
        }
        viewModelScope.launch {
            contactsRepository.contactInvites()
                .catch { /* keep last-known */ }
                .collect { invites ->
                    // ⚠ SHARE_FOLDER only (`contacts-app.md` §9.1): bare invites are the
                    // Contacts app's to complete, and prompting for them here too would
                    // put the same invitation in front of the user twice.
                    redeemedInviteIds = invites
                        .filter {
                            it.status == ContactInvite.Status.REDEEMED &&
                                it.intentKind == ContactInvite.IntentKind.SHARE_FOLDER
                        }
                        .map { it.inviteId }
                    // Completed folder invites are the deferred grant offer's raw material.
                    completedFolderInvites = invites.filter {
                        it.status == ContactInvite.Status.COMPLETED &&
                            it.intentKind == ContactInvite.IntentKind.SHARE_FOLDER &&
                            it.intentLabel.isNotEmpty() &&
                            it.resultFingerprint.isNotEmpty()
                    }
                    _uiState.update {
                        it.copy(hasRedeemedInvites = redeemedInviteIds.isNotEmpty())
                    }
                    recomputeGrantOffers()
                }
        }
        refreshSharedFolders()
        refreshSharedWithMe()
        resumeRedemptions()
        endedSharesMonitor?.let { monitor ->
            viewModelScope.launch {
                monitor.ended.collect { ended ->
                    // ⚠ Only a finished cleanup: the notice says the copy was removed.
                    _uiState.update { state -> state.copy(endedShares = ended.filter { it.cleanedUp }) }
                    if (ended.isNotEmpty()) refreshSharedWithMe()
                }
            }
        }
    }

    /** The member has read that they lost access to [realmId]. */
    fun onEndedShareDismissed(realmId: String) {
        viewModelScope.launch { endedSharesMonitor?.dismiss(realmId) }
    }

    /** *Leave* on a folder shared with me: ask first (§6.1). */
    fun onLeaveRequested(realmId: String) {
        if (_uiState.value.leavingRealmId != null) return
        val realm = _uiState.value.sharedWithMe.firstOrNull { it.sharedRealmId == realmId } ?: return
        _uiState.update { it.copy(pendingLeave = realm, leaveError = null) }
    }

    fun onLeaveDismissed() {
        _uiState.update { it.copy(pendingLeave = null) }
    }

    /** Leave the folder: Control queues the notice for the owner and removes the folder's copy from this device. */
    fun onLeaveConfirmed() {
        val realm = _uiState.value.pendingLeave ?: return
        _uiState.update { it.copy(pendingLeave = null, leavingRealmId = realm.sharedRealmId, leaveError = null) }
        viewModelScope.launch {
            val result = membershipRepository.leave(realm.sharedRealmId)
            _uiState.update {
                it.copy(leavingRealmId = null, leaveError = (result as? RepositoryResult.Error)?.error?.toString())
            }
            endedSharesMonitor?.refresh()
            refreshSharedWithMe()
        }
    }

    /** *Remove from this device* on a folder that is no longer available (§7.2): ask first. */
    fun onRemoveFromDeviceRequested(realmId: String) {
        if (_uiState.value.removingRealmId != null) return
        if (_uiState.value.shareAvailability[realmId]?.unavailable != true) return
        val realm = _uiState.value.sharedWithMe.firstOrNull { it.sharedRealmId == realmId } ?: return
        _uiState.update { it.copy(pendingRemoval = realm, removeError = null) }
    }

    fun onRemoveFromDeviceDismissed() {
        _uiState.update { it.copy(pendingRemoval = null) }
    }

    /** Remove this device's copy of the folder. Control refuses it unless the folder is reported gone. */
    fun onRemoveFromDeviceConfirmed() {
        val realm = _uiState.value.pendingRemoval ?: return
        _uiState.update { it.copy(pendingRemoval = null, removingRealmId = realm.sharedRealmId, removeError = null) }
        viewModelScope.launch {
            val result = membershipRepository.removeUnavailableShare(realm.sharedRealmId)
            _uiState.update {
                it.copy(removingRealmId = null, removeError = (result as? RepositoryResult.Error)?.error?.toString())
            }
            refreshSharedWithMe()
        }
    }

    fun onTabSelected(tab: Tab) {
        _uiState.value = _uiState.value.copy(activeTab = tab)
    }

    /**
     * Re-read the inbound *Shared with me* realms (`getSharedRealmMemberships`
     * filtered to `role = member`, drive-shared-realm-file-model.md §6 Phase 3d.2b).
     * One-shot like [refreshSharedFolders]; re-read on init + on return to the screen.
     */
    fun refreshSharedWithMe() {
        viewModelScope.launch {
            when (val result = readSharedWithMe()) {
                is RepositoryResult.Success ->
                    if (result.value.any { it.name == null }) watchFolderNames()
                is RepositoryResult.Error -> Unit // leave the prior list; empty-state otherwise
            }
        }
        refreshAwaitingAccount()
        refreshShareAvailability()
    }

    /** SL-7: which of these folders are ending or gone. ⚠ An unanswered read leaves the last answer, never clears it. */
    private fun refreshShareAvailability() {
        viewModelScope.launch { readShareAvailability() }
    }

    private suspend fun readShareAvailability() {
        when (val result = membershipRepository.shareAvailability()) {
            is RepositoryResult.Success -> _uiState.update { it.copy(shareAvailability = result.value) }
            is RepositoryResult.Error -> Unit
        }
    }

    /**
     * Re-read [SharedScreenUiState.shareAvailability] every [AVAILABILITY_RECHECK_MS] for as long as the caller runs: the
     * screen calls it while it is shown (`LaunchedEffect`, SwiftUI `.task`). ⚠ Nothing pushes a change: the tracker in
     * Control learns of a closure on a sync cycle, so a screen left open would otherwise never show it, nor offer the
     * removal. Scoped to the screen, not [viewModelScope], so it stops when the screen goes.
     */
    suspend fun watchShareAvailability() {
        var sinceAvailability = 0L
        while (true) {
            delay(SCREEN_RECHECK_MS)
            sinceAvailability += SCREEN_RECHECK_MS
            // ⚠⚠ The grant mailbox and the folder list too (SL-8's D8): a grant posted while this screen was open was
            // picked up by Control's own poll and never shown until Drive relaunched, and a folder left or ended stayed
            // listed. Control polls grants every 30 s while it runs, and so does this, while the screen is shown.
            pollPendingGrantsNow()
            readSharedWithMe()
            if (sinceAvailability >= AVAILABILITY_RECHECK_MS) {
                sinceAvailability = 0L
                readShareAvailability()
            }
        }
    }

    /**
     * A just-accepted folder has no name until its wrapper row syncs, and nothing tells this screen
     * when that happens. Re-read until every folder is named, for a bounded time.
     */
    private fun watchFolderNames() {
        if (folderNameWatch?.isActive == true) return
        folderNameWatch = viewModelScope.launch {
            repeat(FOLDER_NAME_RECHECKS) {
                delay(FOLDER_NAME_RECHECK_MS)
                val result = readSharedWithMe()
                if (result is RepositoryResult.Success && result.value.none { it.name == null }) {
                    return@launch
                }
            }
        }
    }

    private suspend fun readSharedWithMe() = sharedWithMeLock.withLock {
        filesRepository.sharedWithMe().also { result ->
            if (result is RepositoryResult.Success) {
                _uiState.update { state ->
                    state.copy(
                        sharedWithMe = result.value,
                        addToDriveOffer = state.addToDriveOffer?.let { offer ->
                            offer.copy(name = offer.name ?: result.value.firstOrNull { it.sharedRealmId == offer.realmId }?.name)
                        },
                    )
                }
            }
        }.also { result -> if (result is RepositoryResult.Success) addThoseNowNamed(result.value) }
    }

    // ── My Drive placements (drive-shared-placements.md §4.2, §4.5) ──────────

    /** After an accept: ask whether the folder goes in My Drive. A realm already there is not asked about again. */
    private fun offerAddToDrive(realmId: String) {
        if (realmId.isBlank()) return
        val row = _uiState.value.sharedWithMe.firstOrNull { it.sharedRealmId == realmId }
        if (row?.placement != null) return
        _uiState.update { it.copy(addToDriveOffer = AddToDriveOffer(realmId, row?.name)) }
    }

    /** *Not now*: the sheet goes; *Add to My Drive* stays on the folder's row. */
    fun onAddToDriveOfferDismissed() {
        _uiState.update { it.copy(addToDriveOffer = null) }
    }

    /**
     * *Add to My Drive*, at the top level under the folder's own name (§4.2). A name the top level already uses gets a
     * number, as a copy's would (§8 Q1). ⚠ Before the name has synced in, nothing is saved: the folder is put there as
     * soon as its name arrives ([addThoseNowNamed]), because a placement's name is fixed when it is made.
     */
    fun onAddToMyDrive(realmId: String) {
        if (realmId in _uiState.value.placingRealmIds) return
        val name = _uiState.value.sharedWithMe.firstOrNull { it.sharedRealmId == realmId }?.name
            ?: _uiState.value.addToDriveOffer?.takeIf { it.realmId == realmId }?.name
        _uiState.update { it.copy(addToDriveOffer = null, placementError = null) }
        if (name == null) {
            _uiState.update { it.copy(addWhenNamed = it.addWhenNamed + realmId) }
            watchFolderNames()
            return
        }
        place(realmId, name)
    }

    /** *Remove from My Drive*: the folder leaves the user's Drive on every device; the share stays here. */
    fun onRemoveFromMyDrive(realmId: String) {
        if (realmId in _uiState.value.placingRealmIds) return
        _uiState.update { it.copy(placingRealmIds = it.placingRealmIds + realmId, placementError = null) }
        viewModelScope.launch {
            val result = placementLock.withLock { filesRepository.removeSharedFolder(realmId) }
            _uiState.update {
                it.copy(
                    placingRealmIds = it.placingRealmIds - realmId,
                    placementError = (result as? RepositoryResult.Error)?.copyKey(),
                )
            }
            readSharedWithMe()
        }
    }

    fun onPlacementErrorShown() {
        _uiState.update { it.copy(placementError = null) }
    }

    private fun addThoseNowNamed(rows: List<app.tenshu.drive.data.InboundSharedRealm>) {
        val waiting = _uiState.value.addWhenNamed
        if (waiting.isEmpty()) return
        rows.filter { it.sharedRealmId in waiting && it.name != null }.forEach { row ->
            _uiState.update { it.copy(addWhenNamed = it.addWhenNamed - row.sharedRealmId) }
            if (row.placement == null) place(row.sharedRealmId, row.name!!)
        }
        // A share that ended or was left meanwhile is no longer listed: nothing to add.
        val listed = rows.map { it.sharedRealmId }.toSet()
        _uiState.update { it.copy(addWhenNamed = it.addWhenNamed.filter { id -> id in listed }.toSet()) }
    }

    /**
     * ⚠ One placement at a time ([placementLock]), each choosing its name after the one before it landed: two shares
     * both called *Trip*, added in one pass, would otherwise both pick `Trip` and the second be refused.
     */
    private fun place(realmId: String, name: String) {
        if (realmId in _uiState.value.placingRealmIds) return
        _uiState.update { it.copy(placingRealmIds = it.placingRealmIds + realmId) }
        viewModelScope.launch {
            val result = placementLock.withLock {
                val listed = (readSharedWithMe() as? RepositoryResult.Success)?.value
                    ?: _uiState.value.sharedWithMe
                if (listed.firstOrNull { it.sharedRealmId == realmId }?.placement != null) {
                    RepositoryResult.Success(Unit) // already there, from another device or an earlier tap
                } else {
                    val freeName = freeTopLevelName(name, listed)
                    if (freeName == null) RepositoryResult.Error(RepositoryError.Unknown(ErrorCopyKey.UNEXPECTED))
                    else filesRepository.placeSharedFolder(realmId, PlacementNames.ROOT, freeName)
                }
            }
            _uiState.update {
                it.copy(
                    placingRealmIds = it.placingRealmIds - realmId,
                    placementError = (result as? RepositoryResult.Error)?.copyKey(),
                )
            }
            readSharedWithMe()
        }
    }

    /**
     * The first of `name`, `name (2)`, `name (3)`… that neither a personal entry nor a placement uses at the top, or
     * `null` when a personal entry could not be read. Asks Control one name at a time and stops at the first free one,
     * so the usual case is one read.
     */
    private suspend fun freeTopLevelName(name: String, listed: List<app.tenshu.drive.data.InboundSharedRealm>): String? {
        val placed = buildSet {
            listed.mapNotNull { it.placement }.forEach { add(PlacementNames.pathOf(it.parentPath, it.name)) }
            _uiState.value.sharedFolders.forEach { add(PlacementNames.pathOf(it.parentPath, it.name)) }
        }
        for (candidate in PlacementNames.candidates(name)) {
            val path = PlacementNames.pathOf(PlacementNames.ROOT, candidate)
            if (path in placed) continue
            // ⚠ An unreadable answer is not "free": guessing would hand the op a name it then refuses.
            val existing = filesRepository.filesAt(listOf(path)) ?: return null
            if (existing.isEmpty()) return candidate
        }
        return null
    }

    /**
     * Whether an accepted folder is still waiting for this member to create an account (`402` on the acceptance
     * drop). Re-read after every accept and refresh: the outbox retries on each poll, so the notice clears by
     * itself once an account exists.
     */
    private fun refreshAwaitingAccount() {
        viewModelScope.launch { readAwaitingAccount() }
    }

    private suspend fun readAwaitingAccount() {
        when (val result = membershipRepository.realmsAwaitingAccount()) {
            is RepositoryResult.Success -> {
                val waiting = result.value.isNotEmpty()
                _uiState.update { it.copy(needsAccountToJoin = waiting) }
                if (waiting) watchAwaitingAccount()
            }
            is RepositoryResult.Error -> Unit
        }
    }

    private var awaitingAccountWatch: Job? = null

    /**
     * While the notice shows, re-read every [AWAITING_ACCOUNT_RECHECK_MS]. Control's background poll can deliver the
     * acceptance once an account exists, and nothing else tells this screen. Bounded ([AWAITING_ACCOUNT_RECHECKS]),
     * so it never polls forever. A later accept or refresh re-reads anyway.
     */
    private fun watchAwaitingAccount() {
        if (awaitingAccountWatch?.isActive == true) return
        awaitingAccountWatch = viewModelScope.launch {
            repeat(AWAITING_ACCOUNT_RECHECKS) {
                delay(AWAITING_ACCOUNT_RECHECK_MS)
                if (!_uiState.value.needsAccountToJoin) return@launch
                val result = membershipRepository.realmsAwaitingAccount()
                if (result is RepositoryResult.Success && result.value.isEmpty()) {
                    _uiState.update { it.copy(needsAccountToJoin = false) }
                    return@launch
                }
            }
        }
    }

    /**
     * Re-read the Mode-B shared-folder mounts (`listPlacements` is a one-shot op,
     * not a reactive stream like `shares()`). Called on init and whenever the user
     * returns to this screen so a folder just shared elsewhere shows up.
     */
    fun refreshSharedFolders() {
        viewModelScope.launch {
            when (val result = filesRepository.sharedFolders()) {
                is RepositoryResult.Success -> {
                    _uiState.value = _uiState.value.copy(sharedFolders = result.value)
                    // A folder that just became shared can complete a pending offer.
                    recomputeGrantOffers()
                }
                is RepositoryResult.Error -> Unit // leave the prior list; empty-state otherwise
            }
        }
    }

    /**
     * Per-row tap — P1b deferred. The proposal sketches a share-details sheet
     * (copy URL, see opens count, revoke); v1 ships with the row's trailing
     * Revoke action only, so a row click is a no-op for now.
     */
    fun onShareRowClicked(shareId: String) {
        // No-op until the share-details sheet ships (see KDoc).
    }

    /**
     * Trailing-action Revoke. The op DELETEs the relay-side record, so future
     * `GET /share/{id}` returns 410, then flips the local `Share.revoked` flag
     * (Eager-syncs to other realm devices), and the reactive `shares()` flow
     * drops the row. ⚠⚠ When the relay did not confirm, the link may still work:
     * the row stays and [SharedScreenUiState.revokeFailed] says so.
     */
    fun onRevokeShareClicked(shareId: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(revokeFailed = false) }
            val result = filesRepository.revokeShareLink(shareId)
            _uiState.update { it.copy(revokeFailed = result is RepositoryResult.Error) }
        }
    }

    /** The `REDEEMED` banner tap → open the completion prompt for the first one. */
    fun onContactPromptBannerClicked() {
        val inviteId = redeemedInviteIds.firstOrNull() ?: return
        _uiState.update { it.copy(promptInviteId = inviteId) }
    }

    fun onContactPromptDismissed() {
        _uiState.update { it.copy(promptInviteId = null) }
    }

    /** GR-4: open the picker to accept a grant waiting from a connected contact. */
    fun onAcceptFromContactClicked() {
        _uiState.update { it.copy(showAcceptPicker = true, acceptMessage = null) }
    }

    fun onAcceptPickerDismissed() {
        _uiState.update { it.copy(showAcceptPicker = false, acceptMessage = null) }
    }

    /**
     * GR-4 (Option A): pick up + accept a grant from [grantorFingerprint]
     * (`acceptSharedRealmGrant`). On success the realm lands in *Shared with me*;
     * on failure (the common case: no grant blob at the derived address) we show a
     * friendly "nothing shared from {name} yet" notice rather than a raw error.
     */
    fun onAcceptFromContact(grantorFingerprint: String) {
        if (_uiState.value.acceptInProgress) return
        val name = _uiState.value.grantableContacts
            .firstOrNull { it.fingerprint == grantorFingerprint }?.displayName.orEmpty()
        _uiState.update { it.copy(acceptInProgress = true, acceptMessage = null) }
        viewModelScope.launch {
            when (val accepted = membershipRepository.accept(grantorFingerprint)) {
                is RepositoryResult.Success -> {
                    _uiState.update { it.copy(acceptInProgress = false, showAcceptPicker = false) }
                    refreshSharedWithMe()
                    offerAddToDrive(accepted.value)
                }
                is RepositoryResult.Error ->
                    _uiState.update { it.copy(acceptInProgress = false, acceptMessage = name) }
            }
        }
    }

    private fun loadGrantableContacts() {
        viewModelScope.launch {
            val result = contactsRepository.connectedContacts()
            if (result is RepositoryResult.Success) {
                _uiState.update { it.copy(grantableContacts = result.value.filter { c -> c.grantable }) }
                recomputePendingCards()
                recomputeGrantOffers()
            }
        }
    }

    /**
     * GR-6 inbound poll: sweep grantable contacts' grant addresses for waiting grants
     * (`pollPendingGrants`) and surface a card per quarantined grant. Run on init and
     * on return to the screen ([refreshSharedWithMe]'s sibling). Out-of-band-free
     * discovery — grants normally follow an in-person handshake, so a failure just
     * leaves the prior cards.
     */
    fun pollPendingGrants() {
        viewModelScope.launch { pollPendingGrantsNow() }
    }

    private suspend fun pollPendingGrantsNow() {
        when (val result = membershipRepository.pollPendingGrants()) {
            is RepositoryResult.Success -> {
                pendingFingerprints = result.value.map { it.grantorFingerprint }
                recomputePendingCards()
                refreshAwaitingAccount() // the poll just retried any queued acceptance
            }
            is RepositoryResult.Error -> Unit // keep prior cards
        }
    }

    /**
     * GR-6: accept a discovered pending grant (the stored sealed blob is consumed by
     * `acceptSharedRealmGrant`). On success the realm lands in *Shared with me* and the
     * card drops; on failure a friendly notice shows.
     */
    fun onAcceptPendingGrant(grantorFingerprint: String) {
        if (_uiState.value.acceptInProgress) return
        val name = grantorName(grantorFingerprint)
        _uiState.update { it.copy(acceptInProgress = true, acceptMessage = null) }
        viewModelScope.launch {
            when (val accepted = membershipRepository.accept(grantorFingerprint)) {
                is RepositoryResult.Success -> {
                    pendingFingerprints = pendingFingerprints - grantorFingerprint
                    _uiState.update { it.copy(acceptInProgress = false) }
                    recomputePendingCards()
                    refreshSharedWithMe()
                    offerAddToDrive(accepted.value)
                }
                is RepositoryResult.Error ->
                    _uiState.update { it.copy(acceptInProgress = false, acceptMessage = name) }
            }
        }
    }

    /** GR-6: decline (discard) a discovered pending grant (`declinePendingGrant`). */
    fun onDeclinePendingGrant(grantorFingerprint: String) {
        viewModelScope.launch {
            membershipRepository.declinePendingGrant(grantorFingerprint)
            pendingFingerprints = pendingFingerprints - grantorFingerprint
            recomputePendingCards()
        }
    }

    private fun recomputePendingCards() {
        val cards = pendingFingerprints.map { fp ->
            PendingGrantCard(fingerprint = fp, grantorName = grantorName(fp))
        }
        _uiState.update { it.copy(pendingGrants = cards) }
    }

    // ── deferred grant offers (contacts-app.md §9.1 alternative) ─────────────

    /**
     * Grant the contact the realm their finished invite named, then let the recompute drop
     * the card: once they are a member, the offer stops being derivable at all.
     */
    fun onGrantOfferAccepted(inviteId: String) {
        val offer = _uiState.value.grantOffers.firstOrNull { it.inviteId == inviteId } ?: return
        viewModelScope.launch {
            when (membershipRepository.grant(offer.realmId, offer.personId, offer.name)) {
                is RepositoryResult.Success -> recomputeGrantOffers()
                is RepositoryResult.Error ->
                    // Leave the card up: a failed grant is exactly the case where the offer
                    // should still be there to retry.
                    Unit
            }
        }
    }

    /**
     * ⚠ Hides the offer **for this process only**. See [dismissedOffers] — a derived card
     * needs somewhere to remember "no", and the chained design never had to answer that
     * question. Left deliberately shallow so the gap is visible rather than papered over.
     */
    fun onGrantOfferDismissed(inviteId: String) {
        dismissedOffers += inviteId
        recomputeGrantOffers()
    }

    /**
     * Rebuild the offers from what is currently known. Cheap and idempotent, so every input
     * that lands (invites, contacts, shared folders, a completed grant) just calls it.
     *
     * The membership check is a per-realm read, so it runs only for offers that survive the
     * cheap filters — a contact who is already a member must not be offered again, and that
     * is the check that makes the card converge across devices without any stored state.
     */
    private fun recomputeGrantOffers() {
        viewModelScope.launch {
            val contacts = _uiState.value.grantableContacts
            val folders = _uiState.value.sharedFolders
            if (contacts.isEmpty() || folders.isEmpty()) {
                if (_uiState.value.grantOffers.isNotEmpty()) {
                    _uiState.update { it.copy(grantOffers = emptyList()) }
                }
                return@launch
            }

            val candidates = completedFolderInvites.mapNotNull { invite ->
                if (invite.inviteId in dismissedOffers) return@mapNotNull null
                val contact = contacts.firstOrNull { it.fingerprint == invite.resultFingerprint }
                    ?: return@mapNotNull null
                val realmId = folders.firstOrNull { it.name == invite.intentLabel }
                    ?.sharedRealmId
                    ?: return@mapNotNull null
                GrantOfferCard(
                    inviteId = invite.inviteId,
                    personId = contact.personId,
                    realmId = realmId,
                    label = invite.intentLabel,
                    name = contact.displayName.ifEmpty { invite.claimedName },
                )
            }

            // One members() read per distinct realm, not per offer.
            val membersByRealm = candidates.map { it.realmId }.distinct().associateWith { realmId ->
                when (val result = membershipRepository.members(realmId)) {
                    is RepositoryResult.Success -> result.value.map { it.contactFingerprint }
                    // Unknown roster: keep the offer rather than hiding a real one. Offering
                    // a grant twice is harmless (the op is addressed by member); silently
                    // dropping the offer would strand the share.
                    is RepositoryResult.Error -> emptyList()
                }
            }

            val offers = candidates.filter { offer ->
                val fingerprint = completedFolderInvites
                    .first { it.inviteId == offer.inviteId }
                    .resultFingerprint
                fingerprint !in membersByRealm[offer.realmId].orEmpty()
            }
            _uiState.update { it.copy(grantOffers = offers) }
        }
    }

    private fun grantorName(fingerprint: String): String =
        _uiState.value.grantableContacts
            .firstOrNull { it.fingerprint == fingerprint }?.displayName.orEmpty()

    /**
     * §3.2.4 resume: every live invitee-side redemption re-invokes
     * `awaitInviteAck` (re-invoked again on each `PENDING` budget elapse while
     * this VM lives) and shows a waiting row until a terminal state lands.
     */
    private fun resumeRedemptions() {
        viewModelScope.launch {
            val result = contactsRepository.pendingRedemptions()
            val pending = (result as? RepositoryResult.Success)?.value ?: return@launch
            _uiState.update {
                it.copy(
                    resumedRedemptions = pending.map { row ->
                        ResumedRedemption(
                            inviteId = row.inviteId,
                            peerFingerprint = row.peerFingerprint,
                        )
                    }
                )
            }
            pending.forEach { row ->
                launch { awaitAck(row.inviteId) }
            }
        }
    }

    private suspend fun awaitAck(inviteId: String) {
        while (true) {
            val result = contactsRepository.awaitInviteAck(inviteId)
            val ack = (result as? RepositoryResult.Success)?.value
                ?: return // transport failure — resume again next time
            if (ack.status == AwaitInviteAck.Result.PENDING) continue
            _uiState.update { state ->
                state.copy(
                    resumedRedemptions = state.resumedRedemptions.map { row ->
                        if (row.inviteId == inviteId) row.copy(ack = ack) else row
                    }
                )
            }
            return
        }
    }

    private fun ShareModel.toRow(): MyShareRow = MyShareRow(
        shareId = shareId,
        filePath = filePath,
        fileName = fileName,
        createdAtMillis = createdAtMillis,
        expiresAtMillis = expiresAtMillis,
        maxOpens = maxOpens,
        opensSoFar = 0, // TODO(P1b): surface opens count once the relay
        // ShareRecord's `opensSoFar` is queryable from the proxy
        // (the wire piece exists today, the sharer-side read path doesn't —
        // tracked as P1b §9.5 step 1 follow-on).
        revoked = revoked,
    )

    companion object {
        private const val AWAITING_ACCOUNT_RECHECK_MS = 30_000L
        private const val AWAITING_ACCOUNT_RECHECKS = 20
        private const val FOLDER_NAME_RECHECK_MS = 3_000L

        /** How often an open *Shared* screen re-reads which folders are ending or gone (an in-memory read in Control). */
        private const val AVAILABILITY_RECHECK_MS = 60_000L

        /** How often an open Shared screen re-reads its grants and folders: Control's own grant-poll cadence. */
        const val SCREEN_RECHECK_MS = 30_000L
        private const val FOLDER_NAME_RECHECKS = 100
    }
}

/** The copy key a failed placement shows (`drive-shared-placements.md` §4.5, §16): Control's own, or Drive's refusal's. */
private fun RepositoryResult.Error.copyKey(): String = when (val e = error) {
    // A name clash here is the race §9.3 names: another share took the name between the read and the write.
    is app.tenshu.drive.data.RepositoryError.Unknown,
    is app.tenshu.drive.data.RepositoryError.PlacementRefused,
    app.tenshu.drive.data.RepositoryError.AlreadyExists,
    -> e.copyKey().value
    else -> app.tenshu.error.ErrorCopyKey.UNEXPECTED.value
}
