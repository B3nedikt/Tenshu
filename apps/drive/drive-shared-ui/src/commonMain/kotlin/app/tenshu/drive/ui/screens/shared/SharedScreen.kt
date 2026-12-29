package app.tenshu.drive.ui.screens.shared

import app.tenshu.drive.shared.resources.image_preview_more_actions
import app.tenshu.drive.ui.error.driveLabel
import app.tenshu.drive.data.ShareAvailabilityModel
import org.tenshu.core.common.util.TimestampUtil
import org.tenshu.core.common.util.formatTimestamp
import app.tenshu.drive.data.EndedShareModel
import app.tenshu.drive.shared.resources.shared_ended_notice
import app.tenshu.drive.shared.resources.shared_ended_notice_dismiss
import app.tenshu.drive.shared.resources.shared_ended_notice_unnamed
import app.tenshu.drive.shared.resources.shared_ended_notice_stopped
import app.tenshu.drive.shared.resources.shared_ended_notice_stopped_unnamed
import app.tenshu.drive.shared.resources.shared_ended_notice_left
import app.tenshu.drive.shared.resources.shared_ended_notice_left_unnamed
import app.tenshu.drive.shared.resources.shared_with_me_leave
import app.tenshu.drive.shared.resources.shared_add_to_drive
import app.tenshu.drive.shared.resources.shared_add_to_drive_title
import app.tenshu.drive.shared.resources.shared_add_to_drive_title_unnamed
import app.tenshu.drive.shared.resources.shared_add_to_drive_body
import app.tenshu.drive.shared.resources.shared_add_to_drive_not_now
import app.tenshu.drive.shared.resources.shared_add_to_drive_working
import app.tenshu.drive.shared.resources.shared_add_to_drive_error
import app.tenshu.drive.shared.resources.shared_show_in_drive
import app.tenshu.drive.shared.resources.shared_remove_from_drive
import app.tenshu.error.ErrorCopyKey
import app.tenshu.ui.error.label
import app.tenshu.drive.shared.resources.shared_with_me_leave_title
import app.tenshu.drive.shared.resources.shared_with_me_leave_body
import app.tenshu.drive.shared.resources.shared_with_me_leave_cancel
import app.tenshu.drive.shared.resources.shared_with_me_leave_error
import app.tenshu.drive.shared.resources.shared_with_me_closing
import app.tenshu.drive.shared.resources.shared_with_me_unavailable
import app.tenshu.drive.shared.resources.shared_with_me_remove_from_device
import app.tenshu.drive.shared.resources.shared_with_me_remove_title
import app.tenshu.drive.shared.resources.shared_with_me_remove_body
import app.tenshu.drive.shared.resources.shared_with_me_remove_cancel
import app.tenshu.drive.shared.resources.shared_with_me_remove_error
import app.tenshu.ui.chrome.AppDialog
import org.tenshu.identity.EndedShare
import app.tenshu.ui.feedback.AppLoadingIndicator
import app.tenshu.drive.shared.resources.my_shares_error_title
import app.tenshu.drive.shared.resources.shared_with_me_needs_account
import app.tenshu.drive.shared.resources.shared_with_me_needs_account_action
import app.tenshu.drive.shared.resources.my_shares_error_body
import app.tenshu.liststate.ListLoadPhase
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import app.tenshu.ui.chrome.AppBottomSheet
import app.tenshu.ui.chrome.AppTopAppBar
import app.tenshu.drive.shared.resources.Res
import app.tenshu.drive.shared.resources.contact_prompt_banner
import app.tenshu.drive.shared.resources.contact_prompt_grant_body
import app.tenshu.drive.shared.resources.contact_prompt_grant_confirm
import app.tenshu.drive.shared.resources.contact_prompt_grant_skip
import app.tenshu.drive.shared.resources.contact_prompt_grant_title
import app.tenshu.drive.shared.resources.contact_prompt_unnamed
import app.tenshu.drive.shared.resources.shared_with_me_accept_action
import app.tenshu.drive.shared.resources.shared_with_me_accept_none
import app.tenshu.drive.shared.resources.shared_with_me_accept_picker_empty
import app.tenshu.drive.shared.resources.shared_with_me_accept_picker_title
import app.tenshu.drive.shared.resources.shared_with_me_pending_accept
import app.tenshu.drive.shared.resources.shared_with_me_pending_decline
import app.tenshu.drive.shared.resources.shared_with_me_pending_grant_body
import app.tenshu.drive.shared.resources.shared_with_me_pending_grant_title
import app.tenshu.drive.shared.resources.redeem_invite_accepted_title
import app.tenshu.drive.shared.resources.redeem_invite_gone
import app.tenshu.drive.shared.resources.redeem_invite_rejected
import app.tenshu.drive.shared.resources.redeem_invite_waiting_row
import app.tenshu.drive.shared.resources.shared_redeem_invite_action
import app.tenshu.drive.shared.resources.shared_title
import app.tenshu.drive.shared.resources.my_shares_copy_id
import app.tenshu.drive.shared.resources.my_shares_empty_body
import app.tenshu.drive.shared.resources.my_shares_empty_title
import app.tenshu.drive.shared.resources.my_shares_revoke
import app.tenshu.drive.shared.resources.my_shares_revoke_failed
import app.tenshu.drive.shared.resources.shared_folders_links_section
import app.tenshu.drive.shared.resources.shared_folders_section
import app.tenshu.drive.shared.resources.shared_tab_my_shares
import app.tenshu.drive.shared.resources.shared_tab_shared_with_me
import app.tenshu.drive.shared.resources.shared_with_me_empty_body
import app.tenshu.drive.shared.resources.shared_with_me_empty_title
import app.tenshu.drive.shared.resources.shared_with_me_unnamed
import app.tenshu.drive.data.InboundSharedRealm
import app.tenshu.drive.data.SharedFolderModel
import app.tenshu.drive.ui.contacts.ContactPromptDialog
import app.tenshu.drive.ui.contacts.ContactPromptViewModel
import app.tenshu.drive.ui.contacts.displayFingerprint
import app.tenshu.drive.ui.share.ShareLinkUrl
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import org.tenshu.contact.AwaitInviteAck

/**
 * Two-tab Shared destination (`docs/file-sharing.md`).
 *
 * *Shared with me* is empty-state-only — Mode B (named-recipient sharing) lands
 * with `drive-shared-realms.md`. *My shares* projects the realm-wide
 * `FileService.shares` collection with per-row *Copy link* (regenerates the
 * URL fragment from the live VM state — see caveat below) and *Revoke*.
 *
 * **K_share caveat.** A row's *Copy link* button only works for shares minted
 * in the **current session**: the URL fragment (`K_share`) is intentionally
 * never persisted — it's the read capability (A11). Shares minted on another
 * device, or in a prior session, render without a copy affordance for now (the
 * design intent is that the mint sheet itself is where you copy; the *My
 * shares* list is for inspection + revocation).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SharedScreen(
    modifier: Modifier = Modifier,
    onOpenSharedFolder: (realmId: String, name: String) -> Unit = { _, _ -> },
    onRedeemInvite: () -> Unit = {},
    /** *Show in My Drive*: opens the personal folder a share was put in (`drive-shared-placements.md` §4.2). */
    onShowInMyDrive: (parentPath: String) -> Unit = {},
    viewModel: SharedScreenViewModel = koinViewModel(),
) {
    val uiState by viewModel.uiState.collectAsState()
    var overflowOpen by remember { mutableStateOf(false) }
    // SL-7: a closure or an erasure learnt while this screen is open shows without leaving it.
    LaunchedEffect(viewModel) { viewModel.watchShareAvailability() }

    // Use the same chrome pattern as Control's screens (and Drive's own
    // SharedBrowseScreen): a Scaffold + AppTopAppBar. The top app bar consumes the
    // status-bar / display-cutout inset, so the SecondaryTabRow + content clear the system
    // bars uniformly. (Home/Files get this implicitly from their Material 3
    // SearchBar; this tab has no SearchBar, so a bare SecondaryTabRow would otherwise render
    // under the status bar.)
    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            AppTopAppBar(
                title = stringResource(Res.string.shared_title),
                actions = {
                    IconButton(onClick = { overflowOpen = true }) {
                        Icon(
                            Icons.Default.MoreVert,
                            contentDescription = stringResource(Res.string.image_preview_more_actions),
                        )
                    }
                    DropdownMenu(
                        expanded = overflowOpen,
                        onDismissRequest = { overflowOpen = false },
                    ) {
                        DropdownMenuItem(
                            text = {
                                Text(stringResource(Res.string.shared_redeem_invite_action))
                            },
                            onClick = {
                                overflowOpen = false
                                onRedeemInvite()
                            },
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            // §2.3 completion-prompt banner: any invite at REDEEMED, on any
            // device (the flag is synced state). Tap → the prompt dialog.
            if (uiState.hasRedeemedInvites) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = viewModel::onContactPromptBannerClicked),
                ) {
                    Text(
                        text = stringResource(Res.string.contact_prompt_banner),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }

            // Deferred grant offers (`contacts-app.md` §9.1 alternative): a contact who
            // finished a folder handshake but was never actually granted the realm. This is
            // the decoupled replacement for the offer that used to be chained onto the
            // completion prompt — derived from synced rows, so it survives dismissing the
            // prompt, closing the app, or completing the handshake on another device.
            uiState.grantOffers.forEach { offer ->
                Surface(
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = stringResource(
                                Res.string.contact_prompt_grant_title,
                                offer.name.ifEmpty {
                                    stringResource(Res.string.contact_prompt_unnamed)
                                },
                                offer.label,
                            ),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text(
                            text = stringResource(Res.string.contact_prompt_grant_body),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Row {
                            TextButton(
                                onClick = { viewModel.onGrantOfferDismissed(offer.inviteId) },
                            ) {
                                Text(stringResource(Res.string.contact_prompt_grant_skip))
                            }
                            TextButton(
                                onClick = { viewModel.onGrantOfferAccepted(offer.inviteId) },
                            ) {
                                Text(stringResource(Res.string.contact_prompt_grant_confirm))
                            }
                        }
                    }
                }
            }
            SecondaryTabRow(selectedTabIndex = uiState.activeTab.ordinal) {
                Tab.entries.forEach { tab ->
                    Tab(
                        selected = tab == uiState.activeTab,
                        onClick = { viewModel.onTabSelected(tab) },
                        text = { Text(tab.label) },
                    )
                }
            }
            when (uiState.activeTab) {
                Tab.SHARED_WITH_ME -> SharedWithMeContent(
                    realms = uiState.sharedWithMe,
                    resumedRedemptions = uiState.resumedRedemptions,
                    pendingGrants = uiState.pendingGrants,
                    acceptInProgress = uiState.acceptInProgress,
                    needsAccountToJoin = uiState.needsAccountToJoin,
                    endedShares = uiState.endedShares,
                    onDismissEndedShare = viewModel::onEndedShareDismissed,
                    onOpenSharedFolder = onOpenSharedFolder,
                    leavingRealmId = uiState.leavingRealmId,
                    leaveError = uiState.leaveError,
                    onLeave = viewModel::onLeaveRequested,
                    shareAvailability = uiState.shareAvailability,
                    removingRealmId = uiState.removingRealmId,
                    removeError = uiState.removeError,
                    onRemoveFromDevice = viewModel::onRemoveFromDeviceRequested,
                    placingRealmIds = uiState.placingRealmIds,
                    addWhenNamed = uiState.addWhenNamed,
                    placementError = uiState.placementError,
                    onAddToMyDrive = viewModel::onAddToMyDrive,
                    onRemoveFromMyDrive = viewModel::onRemoveFromMyDrive,
                    onShowInMyDrive = onShowInMyDrive,
                    onAcceptClicked = viewModel::onAcceptFromContactClicked,
                    onAcceptPendingGrant = viewModel::onAcceptPendingGrant,
                    onDeclinePendingGrant = viewModel::onDeclinePendingGrant,
                )
                Tab.MY_SHARES -> {
                    if (uiState.revokeFailed) {
                        Text(
                            text = stringResource(Res.string.my_shares_revoke_failed),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }
                    MySharesContent(
                        uiState = uiState,
                        onRevokeClicked = viewModel::onRevokeShareClicked,
                        onShareRowClicked = viewModel::onShareRowClicked,
                        onOpenSharedFolder = onOpenSharedFolder,
                    )
                }
            }
        }
    }

    uiState.promptInviteId?.let { inviteId ->
        val promptViewModel = koinViewModel<ContactPromptViewModel>(
            key = "contact_prompt_$inviteId",
            parameters = { parametersOf(inviteId) }
        )
        ContactPromptDialog(
            viewModel = promptViewModel,
            onDismiss = viewModel::onContactPromptDismissed,
        )
    }

    uiState.pendingLeave?.let { realm ->
        val name = realm.name ?: stringResource(Res.string.shared_with_me_unnamed)
        AppDialog(
            title = stringResource(Res.string.shared_with_me_leave_title, name),
            onDismissRequest = viewModel::onLeaveDismissed,
            confirmLabel = stringResource(Res.string.shared_with_me_leave),
            onConfirm = viewModel::onLeaveConfirmed,
            dismissLabel = stringResource(Res.string.shared_with_me_leave_cancel),
        ) {
            Text(stringResource(Res.string.shared_with_me_leave_body))
        }
    }

    // SL-7 (§7.2): the folder is gone at the relay. ⚠ Only the user's confirmation removes this device's copy.
    uiState.pendingRemoval?.let { realm ->
        val name = realm.name ?: stringResource(Res.string.shared_with_me_unnamed)
        AppDialog(
            title = stringResource(Res.string.shared_with_me_remove_title, name),
            onDismissRequest = viewModel::onRemoveFromDeviceDismissed,
            confirmLabel = stringResource(Res.string.shared_with_me_remove_from_device),
            onConfirm = viewModel::onRemoveFromDeviceConfirmed,
            dismissLabel = stringResource(Res.string.shared_with_me_remove_cancel),
        ) {
            Text(stringResource(Res.string.shared_with_me_remove_body))
        }
    }

    // drive-shared-placements.md §4.2: right after accepting, the choice; *Not now* leaves it on the folder's row.
    uiState.addToDriveOffer?.let { offer ->
        AppDialog(
            title = offer.name?.let { stringResource(Res.string.shared_add_to_drive_title, it) }
                ?: stringResource(Res.string.shared_add_to_drive_title_unnamed),
            onDismissRequest = viewModel::onAddToDriveOfferDismissed,
            confirmLabel = stringResource(Res.string.shared_add_to_drive),
            onConfirm = { viewModel.onAddToMyDrive(offer.realmId) },
            dismissLabel = stringResource(Res.string.shared_add_to_drive_not_now),
        ) {
            Text(stringResource(Res.string.shared_add_to_drive_body))
        }
    }

    if (uiState.showAcceptPicker) {
        AppBottomSheet(
            visible = true,
            onDismissRequest = viewModel::onAcceptPickerDismissed,
        ) {
            AcceptGrantPickerSheet(
                contacts = uiState.grantableContacts,
                inProgress = uiState.acceptInProgress,
                nothingFromName = uiState.acceptMessage,
                onAccept = viewModel::onAcceptFromContact,
            )
        }
    }
}

/** GR-4 (Option A): pick a connected contact to accept a shared folder from. */
@Composable
private fun AcceptGrantPickerSheet(
    contacts: List<app.tenshu.drive.data.ContactModel>,
    inProgress: Boolean,
    nothingFromName: String?,
    onAccept: (grantorFingerprint: String) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = stringResource(Res.string.shared_with_me_accept_picker_title),
            style = MaterialTheme.typography.titleMedium,
        )
        if (contacts.isEmpty()) {
            Text(
                text = stringResource(Res.string.shared_with_me_accept_picker_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        contacts.forEach { contact ->
            Text(
                text = contact.displayName.ifEmpty {
                    stringResource(Res.string.contact_prompt_unnamed)
                },
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = !inProgress) { onAccept(contact.fingerprint) }
                    .padding(vertical = 12.dp),
            )
        }
        nothingFromName?.let { name ->
            Text(
                text = stringResource(
                    Res.string.shared_with_me_accept_none,
                    name.ifEmpty { stringResource(Res.string.contact_prompt_unnamed) },
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private val Tab.label: String
    @Composable
    get() = when (this) {
        Tab.SHARED_WITH_ME -> stringResource(Res.string.shared_tab_shared_with_me)
        Tab.MY_SHARES -> stringResource(Res.string.shared_tab_my_shares)
    }

@Composable
private fun SharedWithMeContent(
    realms: List<InboundSharedRealm>,
    resumedRedemptions: List<ResumedRedemption>,
    pendingGrants: List<PendingGrantCard>,
    acceptInProgress: Boolean,
    needsAccountToJoin: Boolean,
    endedShares: List<EndedShareModel>,
    onDismissEndedShare: (realmId: String) -> Unit,
    onOpenSharedFolder: (realmId: String, name: String) -> Unit,
    leavingRealmId: String?,
    leaveError: String?,
    onLeave: (realmId: String) -> Unit,
    shareAvailability: Map<String, ShareAvailabilityModel>,
    removingRealmId: String?,
    removeError: String?,
    onRemoveFromDevice: (realmId: String) -> Unit,
    placingRealmIds: Set<String>,
    addWhenNamed: Set<String>,
    placementError: String?,
    onAddToMyDrive: (realmId: String) -> Unit,
    onRemoveFromMyDrive: (realmId: String) -> Unit,
    onShowInMyDrive: (parentPath: String) -> Unit,
    onAcceptClicked: () -> Unit,
    onAcceptPendingGrant: (fingerprint: String) -> Unit,
    onDeclinePendingGrant: (fingerprint: String) -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        leaveError?.let { message ->
            Text(
                text = stringResource(Res.string.shared_with_me_leave_error, message),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        removeError?.let { message ->
            Text(
                text = stringResource(Res.string.shared_with_me_remove_error, message),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        placementError?.let { key ->
            Text(
                text = stringResource(Res.string.shared_add_to_drive_error, ErrorCopyKey(key).driveLabel()),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        // An accepted folder the relay will not let this member join without an account (402): say so, and
        // offer the way to make one. Never a silent wait — the acceptance is retried meanwhile.
        if (needsAccountToJoin) NeedsAccountCard()
        endedShares.forEach { ended ->
            EndedShareCard(ended = ended, onDismiss = { onDismissEndedShare(ended.realmId) })
        }
        // GR-6: discovered pending grants (the inbound poll) — a card per quarantined
        // grant with explicit Accept / Decline. Rendered above the inbound list.
        pendingGrants.forEach { card ->
            PendingGrantCardItem(
                card = card,
                acceptInProgress = acceptInProgress,
                onAccept = { onAcceptPendingGrant(card.fingerprint) },
                onDecline = { onDeclinePendingGrant(card.fingerprint) },
            )
        }
        // GR-4: a contact can grant me a folder out-of-band; this is how I pick
        // it up (Option A — pickup+accept by contact, no in-app discovery).
        TextButton(
            onClick = onAcceptClicked,
            modifier = Modifier.padding(horizontal = 8.dp),
        ) {
            Text(stringResource(Res.string.shared_with_me_accept_action))
        }
        if (realms.isEmpty() && resumedRedemptions.isEmpty()) {
            Column(modifier = Modifier.fillMaxSize().padding(24.dp)) {
                Text(
                    text = stringResource(Res.string.shared_with_me_empty_title),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = stringResource(Res.string.shared_with_me_empty_body),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            return@Column
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // §3.2.4 resumed redemptions: a waiting row per live invite-ack wait,
            // flipping to its terminal copy when the ack lands.
            items(resumedRedemptions, key = { "redeem:${it.inviteId}" }) { row ->
                ResumedRedemptionRowItem(row)
            }
            items(realms, key = { "inbound:${it.sharedRealmId}" }) { realm ->
                InboundRealmRowItem(
                    realm = realm,
                    leaving = leavingRealmId == realm.sharedRealmId,
                    onOpenSharedFolder = onOpenSharedFolder,
                    onLeave = { onLeave(realm.sharedRealmId) },
                    availability = shareAvailability[realm.sharedRealmId],
                    removing = removingRealmId == realm.sharedRealmId,
                    onRemoveFromDevice = { onRemoveFromDevice(realm.sharedRealmId) },
                    placing = realm.sharedRealmId in placingRealmIds || realm.sharedRealmId in addWhenNamed,
                    placementBusy = realm.sharedRealmId in placingRealmIds,
                    onAddToMyDrive = { onAddToMyDrive(realm.sharedRealmId) },
                    onRemoveFromMyDrive = { onRemoveFromMyDrive(realm.sharedRealmId) },
                    onShowInMyDrive = onShowInMyDrive,
                )
            }
        }
    }
}

/** Access to a folder ended on this device. ⚠ Says what happened here, and never that the files are gone everywhere. */
@Composable
private fun EndedShareCard(ended: EndedShareModel, onDismiss: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Text(
                text = when (ended.reason) {
                    EndedShare.Reason.STOPPED -> ended.name?.let { stringResource(Res.string.shared_ended_notice_stopped, it) }
                        ?: stringResource(Res.string.shared_ended_notice_stopped_unnamed)
                    EndedShare.Reason.LEFT -> ended.name?.let { stringResource(Res.string.shared_ended_notice_left, it) }
                        ?: stringResource(Res.string.shared_ended_notice_left_unnamed)
                    else -> ended.name?.let { stringResource(Res.string.shared_ended_notice, it) }
                        ?: stringResource(Res.string.shared_ended_notice_unnamed)
                },
                style = MaterialTheme.typography.bodyMedium,
            )
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(Res.string.shared_ended_notice_dismiss))
                }
            }
        }
    }
}

/**
 * GR-6: a discovered pending grant — the grantor's name (or a generic label until
 * contacts load) with explicit *Accept* / *Decline*. The whole inbound poll exists to
 * give the user a deliberate choice (D4: contact ≠ consent to receive bytes).
 */
@Composable
private fun PendingGrantCardItem(
    card: PendingGrantCard,
    acceptInProgress: Boolean,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Text(
                text = stringResource(
                    Res.string.shared_with_me_pending_grant_title,
                    card.grantorName.ifEmpty { stringResource(Res.string.contact_prompt_unnamed) },
                ),
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                text = stringResource(Res.string.shared_with_me_pending_grant_body),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(onClick = onDecline, enabled = !acceptInProgress) {
                    Text(stringResource(Res.string.shared_with_me_pending_decline))
                }
                TextButton(onClick = onAccept, enabled = !acceptInProgress) {
                    Text(stringResource(Res.string.shared_with_me_pending_accept))
                }
            }
        }
    }
}

@Composable
private fun ResumedRedemptionRowItem(row: ResumedRedemption) {
    val ack = row.ack
    val text = when (ack?.status) {
        null, AwaitInviteAck.Result.PENDING ->
            stringResource(Res.string.redeem_invite_waiting_row)
        AwaitInviteAck.Result.ACCEPTED -> stringResource(
            Res.string.redeem_invite_accepted_title,
        ) + ": " + ack.peerName.ifEmpty { stringResource(Res.string.contact_prompt_unnamed) }
        AwaitInviteAck.Result.REJECTED -> stringResource(Res.string.redeem_invite_rejected)
        else -> stringResource(Res.string.redeem_invite_gone)
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            text = displayFingerprint(row.peerFingerprint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun InboundRealmRowItem(
    realm: InboundSharedRealm,
    leaving: Boolean,
    onOpenSharedFolder: (realmId: String, name: String) -> Unit,
    onLeave: () -> Unit,
    availability: ShareAvailabilityModel? = null,
    removing: Boolean = false,
    onRemoveFromDevice: () -> Unit = {},
    placing: Boolean = false,
    placementBusy: Boolean = false,
    onAddToMyDrive: () -> Unit = {},
    onRemoveFromMyDrive: () -> Unit = {},
    onShowInMyDrive: (parentPath: String) -> Unit = {},
) {
    // The name is read from the realm's wrapper-root SharedFile (3d.2b-i); until
    // that node has synced in it's null, so show a neutral fallback label.
    val displayName = realm.name ?: stringResource(Res.string.shared_with_me_unnamed)
    // SL-7 (§7.2): the relay erased the folder. Its copy stays here until the user removes it.
    if (availability?.unavailable == true) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = stringResource(Res.string.shared_with_me_unavailable, displayName),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.clickable { onOpenSharedFolder(realm.sharedRealmId, displayName) },
            )
            TextButton(onClick = onRemoveFromDevice, enabled = !removing) {
                Text(stringResource(Res.string.shared_with_me_remove_from_device))
            }
        }
        return
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = displayName,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier
                    .weight(1f)
                    .clickable { onOpenSharedFolder(realm.sharedRealmId, displayName) },
            )
            // §6.1: a member can always leave. Disabled while it runs, so a second tap cannot leave twice.
            TextButton(onClick = onLeave, enabled = !leaving) {
                Text(stringResource(Res.string.shared_with_me_leave))
            }
        }
        // drive-shared-placements.md §4.2: the same choice the accept sheet offered, for as long as the share lasts.
        // ⚠ Unknown placements offer nothing: *Add* on a share already added would place it twice.
        if (realm.placementKnown) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val placement = realm.placement
                when {
                    placing -> Text(
                        text = stringResource(Res.string.shared_add_to_drive_working),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    placement == null -> TextButton(onClick = onAddToMyDrive, enabled = !placementBusy) {
                        Text(stringResource(Res.string.shared_add_to_drive))
                    }
                    else -> {
                        TextButton(onClick = { onShowInMyDrive(placement.parentPath) }) {
                            Text(stringResource(Res.string.shared_show_in_drive))
                        }
                        TextButton(onClick = onRemoveFromMyDrive, enabled = !placementBusy) {
                            Text(stringResource(Res.string.shared_remove_from_drive))
                        }
                    }
                }
            }
        }
        // SL-7 (§7.2): the owner's account closed; the date comes from a closure record Control verified.
        availability?.erasesAt?.let { erasesAt ->
            Text(
                text = stringResource(Res.string.shared_with_me_closing, TimestampUtil.formatTimestamp(erasesAt)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun MySharesContent(
    uiState: SharedScreenUiState,
    onRevokeClicked: (String) -> Unit,
    onShareRowClicked: (String) -> Unit,
    onOpenSharedFolder: (realmId: String, name: String) -> Unit,
) {
    // *My shares* (outbound) groups the two share modes: Mode-B shared folders
    // (drive-shared-realm-file-model.md §6 Phase 3d) + Mode-A link shares. Empty
    // only when neither exists.
    if (uiState.myShares.isEmpty() && uiState.sharedFolders.isEmpty()) {
        // ⚠ Three states, not two. `myShares` comes from a reactive read that used to fold its
        // failure to an empty list, so a broken read rendered as "You haven't shared anything
        // yet" — a claim about what the user has done, made when the read that would know had
        // failed. `sharedFolders` is derived locally, so only the shares half needs the phase.
        when (uiState.mySharesLoad) {
            ListLoadPhase.LOADING -> Box(
                Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                AppLoadingIndicator()
            }

            // No retry button — the read retries itself (see [FilesList]).
            ListLoadPhase.FAILED -> Column(modifier = Modifier.fillMaxSize().padding(24.dp)) {
                Text(
                    text = stringResource(Res.string.my_shares_error_title),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = stringResource(Res.string.my_shares_error_body),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }

            ListLoadPhase.LOADED -> Column(modifier = Modifier.fillMaxSize().padding(24.dp)) {
                Text(
                    text = stringResource(Res.string.my_shares_empty_title),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = stringResource(Res.string.my_shares_empty_body),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (uiState.sharedFolders.isNotEmpty()) {
            item(key = "folders-header") {
                SectionHeader(stringResource(Res.string.shared_folders_section))
            }
            items(uiState.sharedFolders, key = { "realm:${it.sharedRealmId}" }) { folder ->
                SharedFolderRowItem(
                    folder = folder,
                    onClick = { onOpenSharedFolder(folder.sharedRealmId, folder.name) },
                )
            }
        }
        if (uiState.myShares.isNotEmpty()) {
            item(key = "links-header") {
                SectionHeader(stringResource(Res.string.shared_folders_links_section))
            }
            items(uiState.myShares, key = { it.shareId }) { row ->
                MyShareRowItem(
                    row = row,
                    onRevokeClicked = onRevokeClicked,
                    onShareRowClicked = onShareRowClicked,
                )
            }
        }
    }
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun SharedFolderRowItem(folder: SharedFolderModel, onClick: () -> Unit) {
    // Tapping browses the realm via the shared-realm read ops (3d.2b): the
    // SharedBrowse destination lists `listSharedFolder` and opens `readSharedFile`.
    Column(modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Text(
            text = folder.name,
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            text = folder.parentPath,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun MyShareRowItem(
    row: MyShareRow,
    onRevokeClicked: (String) -> Unit,
    onShareRowClicked: (String) -> Unit,
) {
    @Suppress("DEPRECATION")
    val clipboardManager = LocalClipboardManager.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = row.fileName,
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                text = row.filePath,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(
            onClick = {
                // Copy the relay-side path-shaped URL only (no fragment) —
                // the URL fragment is the secret key and is not persisted
                // anywhere by design (A11). The mint sheet is where the
                // user copies the full capability URL. Shared with iOS'
                // My-shares row menu via `ShareLinkUrl.pathOnly`.
                clipboardManager.setText(AnnotatedString(ShareLinkUrl.pathOnly(row.shareId)))
            }
        ) {
            Text(stringResource(Res.string.my_shares_copy_id))
        }
        TextButton(onClick = { onRevokeClicked(row.shareId) }) {
            Text(stringResource(Res.string.my_shares_revoke))
        }
    }
}

/** "Create a free account so the owner sees that you joined", with a way to Control, where accounts are made. */
@Composable
private fun NeedsAccountCard() {
    val openControl = app.tenshu.ui.topics.rememberStorageSetupAction()
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(Res.string.shared_with_me_needs_account),
                style = MaterialTheme.typography.bodyMedium,
            )
            // ⚠ `null` = Control is not reachable from this app (desktop, not installed): the text still says what
            // to do, so the card degrades to text alone rather than a dead button.
            if (openControl != null) {
                TextButton(onClick = openControl) {
                    Text(stringResource(Res.string.shared_with_me_needs_account_action))
                }
            }
        }
    }
}
