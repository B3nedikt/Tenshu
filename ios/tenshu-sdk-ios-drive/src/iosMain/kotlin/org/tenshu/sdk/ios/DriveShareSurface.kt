package org.tenshu.sdk.ios

import app.tenshu.drive.data.EndedShareModel
import app.tenshu.drive.data.EndedSharesMonitor
import app.tenshu.drive.data.ContactsRepository
import app.tenshu.drive.data.FilesRepository
import app.tenshu.drive.data.MembershipRepository
import app.tenshu.drive.data.SharedFolderEntry
import app.tenshu.drive.data.SharedFolderModel
import app.tenshu.drive.ui.screens.shared.PlacementNames
import app.tenshu.error.ErrorCopyKey
import app.tenshu.drive.ui.access.InviteLinkUiState
import app.tenshu.drive.ui.access.InviteLinkViewModel
import app.tenshu.drive.ui.access.ManageAccessViewModel
import app.tenshu.drive.ui.contacts.ContactPromptUiState
import app.tenshu.drive.ui.contacts.ContactPromptViewModel
import app.tenshu.drive.ui.contacts.RedeemInviteViewModel
import app.tenshu.drive.ui.contacts.RedeemInviteUiState
import app.tenshu.drive.ui.screens.shared.SharedBrowseViewModel
import app.tenshu.drive.ui.screens.shared.SharedScreenViewModel
import app.tenshu.drive.ui.share.CreateShareLinkViewModel
import app.tenshu.drive.ui.share.CreateShareLinkUiState
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArrayOf
import kotlinx.cinterop.memScoped
import org.tenshu.contact.common.personInitials
import org.tenshu.core.common.util.formatTimestamp
import platform.Foundation.NSData
import platform.Foundation.create
import org.tenshu.core.file.shared.SharedFile

/**
 * Wires the file-**sharing** view models for the SwiftUI client (full-parity step B, sharing cluster):
 * the create-share-link sheet and the Manage Access screen, over the injected [FilesRepository] (plus
 * the contacts + membership repos for access management).
 *
 * The parameterless prod entry points bind whatever [DriveReadSurface] has installed — fakes by
 * default (so previews/tests/no-proxy bring-up work), or the real `:contact-service` + GR shared-realm
 * repos once [DriveReadSurface.installRealClient] swaps in the live client over the EPC channel. The
 * explicit-deps overloads stay for tests, which install their own configured fakes. The bound Manage
 * Access screen reads the access list + revokes/removes/grants and produces an *invite someone*
 * link/QR ([inviteLink]); the SAS-confirm + completion-prompt + invitee-side redemption handshake
 * steps are a deferred follow-up.
 */
object DriveShareSurface {

    /** Create-share-link sheet for [filePath]. */
    fun createShareLink(filePath: String): CreateShareLinkViewModel =
        createShareLink(DriveReadSurface.installedRepository(), filePath)

    fun createShareLink(repository: FilesRepository, filePath: String): CreateShareLinkViewModel =
        CreateShareLinkViewModel(repository, filePath)

    /** Manage Access screen for the folder at [folderPath]. */
    fun manageAccess(folderPath: String): ManageAccessViewModel =
        manageAccess(
            DriveReadSurface.installedRepository(),
            DriveReadSurface.installedContactsRepository(),
            DriveReadSurface.installedMembershipRepository(),
            folderPath,
        )

    fun manageAccess(
        filesRepository: FilesRepository,
        contactsRepository: ContactsRepository,
        membershipRepository: MembershipRepository,
        folderPath: String,
    ): ManageAccessViewModel =
        ManageAccessViewModel(filesRepository, contactsRepository, membershipRepository, folderPath)

    /**
     * *Invite someone* sheet — generate a one-session contact-invite link/QR for [folderName] (the
     * advisory intent label, `""` outside a folder). Mirrors [createShareLink]: generate → hand out.
     */
    fun inviteLink(folderName: String): InviteLinkViewModel =
        inviteLink(DriveReadSurface.installedContactsRepository(), folderName)

    fun inviteLink(contactsRepository: ContactsRepository, folderName: String): InviteLinkViewModel =
        InviteLinkViewModel(contactsRepository, folderName)

    /** The Shared destination — *My shares* + *Shared with me* + inbound pending grants. */
    fun sharedWithMe(): SharedScreenViewModel =
        sharedWithMe(
            DriveReadSurface.installedRepository(),
            DriveReadSurface.installedContactsRepository(),
            DriveReadSurface.installedMembershipRepository(),
        )

    fun sharedWithMe(
        filesRepository: FilesRepository,
        contactsRepository: ContactsRepository,
        membershipRepository: MembershipRepository,
    ): SharedScreenViewModel =
        SharedScreenViewModel(filesRepository, contactsRepository, membershipRepository, endedSharesMonitor)

    // App-scoped: a viewer outlives the screen that opened it, and must hear that access ended.
    internal val endedSharesMonitor by lazy { EndedSharesMonitor(DriveReadSurface.installedMembershipRepository()) }

    /** At launch, once the real repositories are installed: the monitor binds the one installed when first read. */
    internal fun startEndedShareChecks() = endedSharesMonitor.start()

    /** The folder's name for the notice, or `null` if it never synced. */
    fun endedShareName(share: EndedShareModel): String? = share.name

    /** The owner stopped sharing the folder (`shared-realm-lifecycle.md` §6.2): the notice says so. */
    fun endedShareWasStopped(share: EndedShareModel): Boolean = share.reason == org.tenshu.identity.EndedShare.Reason.STOPPED

    /** This member left the folder (§6.1). */
    fun endedShareWasLeft(share: EndedShareModel): Boolean = share.reason == org.tenshu.identity.EndedShare.Reason.LEFT

    /** Manage access's removal, grant or share error, in the catalogue's words (SL-8's D1), or `null`. */
    fun shareErrorLabel(state: app.tenshu.drive.ui.access.ManageAccessUiState): String? =
        (state.removeError ?: state.grantError ?: state.shareError)?.let(ErrorCopySurface::labelForKey)

    /**
     * A person's monogram for the Share screen (`drive-manage-access-ux.md` §10.4): up to two initials, the same rule
     * Contacts and the Compose Share screen draw with, so a person reads the same everywhere.
     */
    fun initials(name: String): String = personInitials(name)

    /**
     * The photos on the user's own Contacts cards for the people the Share screen draws, by `personId` (§10.4), as
     * `NSData` because `KotlinByteArray`'s whole Swift surface is a per-byte getter. ⚠ A copy of every photo: call it
     * when [app.tenshu.drive.ui.access.ManageAccessUiState.contactPhotosVersion] moves, never from a view's `body`.
     */
    fun photoData(state: app.tenshu.drive.ui.access.ManageAccessUiState): Map<String, NSData> =
        state.contactPhotos.mapNotNull { (personId, bytes) -> bytes.toNSData()?.let { personId to it } }.toMap()

    /** The `personId` of the contact holding key [fingerprint] (a member's or an invitee's), or `null` if none is mine. */
    fun personIdForKey(state: app.tenshu.drive.ui.access.ManageAccessUiState, fingerprint: String): String? =
        state.contactPersonIds[fingerprint]

    /** Manage access's stop or undo error, in the catalogue's words, or `null`. */
    fun stopErrorLabel(state: app.tenshu.drive.ui.access.ManageAccessUiState): String? =
        state.stopError?.let(ErrorCopySurface::labelForKey)

    /** *Undo until …* for a stopped folder, or empty when the relay gave no time. */
    fun stoppedUntilLabel(stop: app.tenshu.drive.data.StoppedShareModel): String =
        if (stop.erasesAt > 0L) {
            org.tenshu.core.common.util.TimestampUtil.formatTimestamp(stop.erasesAt)
        } else {
            ""
        }

    /**
     * SL-7 (`shared-realm-lifecycle.md` §7.2): the date a folder shared with me stops being available, from a closure
     * record Control verified, or `null` when it is not ending. A helper because the state's map is awkward in Swift.
     */
    fun shareClosingLabel(state: app.tenshu.drive.ui.screens.shared.SharedScreenUiState, realmId: String): String? =
        state.shareAvailability[realmId]?.erasesAt?.let { org.tenshu.core.common.util.TimestampUtil.formatTimestamp(it) }

    /** SL-7: the relay says the folder is gone; the app offers *Remove from this device*. */
    fun shareUnavailable(state: app.tenshu.drive.ui.screens.shared.SharedScreenUiState, realmId: String): Boolean =
        state.shareAvailability[realmId]?.unavailable == true

    /** The id of a shared realm's root, where a browse of the whole folder starts. */
    val sharedRootParentId: String get() = SharedFile.ROOT_PARENT

    /**
     * Where the folder shared with this member sits in their Files (`drive-shared-placements.md` §4.2): the placement
     * folder's own path, which *Move* addresses as its source. A helper because `PlacementNames` is not exported.
     */
    fun placementPath(placement: SharedFolderModel): String = PlacementNames.pathOf(placement.parentPath, placement.name)

    /**
     * The words for a failed *Add to Files* / *Remove from Files* (`SharedScreenUiState.placementError`,
     * `FilesScreenViewModel.placementError`), which carry an `ErrorCopyKey` value, never a sentence.
     */
    fun placementErrorLabel(key: String): String = when (ErrorCopyKey(key)) {
        // Drive's own refusals (`drive-shared-placements.md` §16), worded as the Compose twin's `strings.xml`.
        app.tenshu.drive.data.DriveErrorKeys.PLACEMENT_TRASH ->
            "A shared folder can't go in the Trash. To take it out of your Files, use Remove from Files."
        app.tenshu.drive.data.DriveErrorKeys.PLACEMENT_INSIDE_SHARE -> "A shared folder can't go inside another shared folder."
        app.tenshu.drive.data.DriveErrorKeys.PLACEMENT_PARENT_GONE -> "That folder is no longer there."
        app.tenshu.drive.data.DriveErrorKeys.PLACEMENT_ENDED -> "You no longer have access to this shared folder."
        else -> ErrorCopySurface.labelForKey(ErrorCopyKey(key))
    }

    /** The move picker's token for a refused shared-folder move (`MovePickerViewModel.ERROR_PLACEMENT_*`), worded. */
    fun placementRefusalLabel(token: String): String = placementErrorLabel(
        when (token) {
            app.tenshu.drive.ui.screens.movepicker.MovePickerViewModel.ERROR_PLACEMENT_TRASH ->
                app.tenshu.drive.data.DriveErrorKeys.PLACEMENT_TRASH
            app.tenshu.drive.ui.screens.movepicker.MovePickerViewModel.ERROR_PLACEMENT_INSIDE_SHARE ->
                app.tenshu.drive.data.DriveErrorKeys.PLACEMENT_INSIDE_SHARE
            app.tenshu.drive.ui.screens.movepicker.MovePickerViewModel.ERROR_PLACEMENT_PARENT_GONE ->
                app.tenshu.drive.data.DriveErrorKeys.PLACEMENT_PARENT_GONE
            app.tenshu.drive.ui.screens.movepicker.MovePickerViewModel.ERROR_PLACEMENT_ENDED ->
                app.tenshu.drive.data.DriveErrorKeys.PLACEMENT_ENDED
            else -> ErrorCopyKey.UNEXPECTED
        }.value,
    )

    /** One folder level of the shared realm [realmId]. */
    fun sharedBrowse(realmId: String, parentFileId: String, title: String): SharedBrowseViewModel =
        SharedBrowseViewModel(realmId, parentFileId, title, DriveReadSurface.installedRepository())

    /**
     * [entry]'s stored thumbnail for [maxPx] on the longest edge (`drive-shared-placements.md` §11.4), through [model]
     * so a listing's re-reads do not fetch it again; `null` draws the row's icon.
     */
    suspend fun sharedThumbnail(model: SharedBrowseViewModel, entry: SharedFolderEntry, maxPx: Int): NSData? =
        model.thumbnail(entry, maxPx)?.toNSData()

    /**
     * The inviter-side *completion prompt* for the REDEEMED invite [inviteId] (handshake §2.3): confirm
     * the SAS, name the contact, accept/decline. Opened from the *Shared* REDEEMED banner / a Manage
     * Access REDEEMED row.
     *
     * ⚠ The grant offer for a `SHARE_FOLDER` invite no longer rides on this — it is a deferred card
     * derived from the COMPLETED row (`contacts-app.md` §9.1), which is what dropped this surface's
     * `FilesRepository` + `MembershipRepository` arguments.
     */
    fun contactPrompt(inviteId: String): ContactPromptViewModel =
        contactPrompt(DriveReadSurface.installedContactsRepository(), inviteId)

    fun contactPrompt(
        contactsRepository: ContactsRepository,
        inviteId: String,
    ): ContactPromptViewModel =
        ContactPromptViewModel(contactsRepository, inviteId)

    /**
     * The invitee-side *redeem an invite* flow (handshake §3): paste/parse a link → confirm your name →
     * redeem → wait for the inviter's ack (resumable). [initialLink] pre-fills a scanned/deep-linked
     * value (`null` = manual paste entry).
     */
    /**
     * The redeem failure as copy. ⚠ `RedeemInviteUiState.errorMessage` became
     * `errorCopyKey: ErrorCopyKey?` when the error-copy catalogue landed, and `RedeemInviteSheet`
     * kept reading the old field — which is why `drive-ios` stopped compiling. The key names an
     * entry in the shared catalogue, so the copy is resolved here rather than restated in Swift
     * (unlike `pasteError`, whose copy is Swift-side by design).
     */
    fun redeemInviteErrorMessage(state: RedeemInviteUiState): String? =
        state.errorCopyKey?.let { ErrorCopySurface.labelForKey(it) }

    /**
     * The completion prompt's failure as copy — the same resolution, for the same reason. ⚠⚠ The
     * Swift sheet used to read `ContactPromptUiState.errorMessage`, which held the repository
     * error's `toString()`; threat model T-CI-10's refusals carry their remedy in the catalogue.
     */
    fun contactPromptErrorMessage(state: ContactPromptUiState): String? =
        state.errorCopyKey?.let { ErrorCopySurface.labelForKey(it) }

    /**
     * The share-link sheet's failure as copy, likewise resolved from its key. Null when the failure
     * is [createShareLinkNeedsSync]: the sheet words that one itself, by whether Control is installed.
     */
    fun createShareLinkErrorMessage(state: CreateShareLinkUiState): String? =
        state.errorCopyKey?.takeUnless { createShareLinkNeedsSync(state) }?.let { ErrorCopySurface.labelForKey(it) }

    /**
     * The link failed for want of a storage plan: the relay keeps a shared file's copy, so a link
     * needs sync (the relay's `402`, or the share op's own capacity check). On a phone set up without
     * Tenshu Control this is the ordinary answer, not a fault (`ios-standalone-first-launch.md`).
     */
    fun createShareLinkNeedsSync(state: CreateShareLinkUiState): Boolean =
        state.errorCopyKey == NO_STORAGE_COPY_KEY

    /** The invite-link sheet's failure as copy, likewise resolved from its key. */
    fun inviteLinkErrorMessage(state: InviteLinkUiState): String? =
        state.errorCopyKey?.let { ErrorCopySurface.labelForKey(it) }

    fun redeemInvite(initialLink: String?): RedeemInviteViewModel =
        redeemInvite(DriveReadSurface.installedContactsRepository(), initialLink)

    fun redeemInvite(contactsRepository: ContactsRepository, initialLink: String?): RedeemInviteViewModel =
        RedeemInviteViewModel(contactsRepository, initialLink)
}

/** `null` for an empty array, which has no address to take and is no photo either. */
@OptIn(ExperimentalForeignApi::class)
private fun ByteArray.toNSData(): NSData? {
    if (isEmpty()) return null
    return memScoped { NSData.create(bytes = allocArrayOf(this@toNSData), length = size.toULong()) }
}

/** `NoStorageError`'s copy key (`ErrorCopyKey.kt`'s derivation of `tenshu/storage/error/no-storage`). */
private val NO_STORAGE_COPY_KEY = ErrorCopyKey("error_no_storage")
