package app.tenshu.drive.ui.access

import app.tenshu.drive.data.ContactInviteModel
import app.tenshu.drive.data.ContactModel
import app.tenshu.drive.data.InvitationModel
import app.tenshu.drive.data.MemberModel
import app.tenshu.drive.domain.StorageGateDecision
import org.tenshu.core.file.BACKUP_ROOT

/**
 * State for [ManageAccessScreen] (`docs/proposals/drive-manage-access-ux.md`
 * §10). The screen pins "You — Owner" unconditionally; when the folder backs a
 * shared realm the list also carries cross-user [members] (GR-4) and a grant
 * action over [grantableContacts].
 */
data class ManageAccessUiState(
    val folderPath: String,
    /** Sheet header + the invite's advisory `intentLabel`. */
    val folderName: String,
    /** True when a `sharedFolders()` row matches this folder (Mode-B realm). */
    val backsSharedRealm: Boolean = false,
    /** The realm this folder backs (when I own it) — the grant/roster target. */
    val sharedRealmId: String? = null,
    /** Invite rows filtered to this folder's intent label (v1 approximation). */
    val invites: List<ContactInviteModel> = emptyList(),
    /**
     * Cross-user members of [sharedRealmId] (`getRealmMembers`, role = member;
     * the owner is the pinned "You — Owner" row, not repeated here). GR-4.
     */
    val members: List<MemberModel> = emptyList(),
    /**
     * Grants of [sharedRealmId] still waiting for the member to accept — the "invited" state
     * (`shared-realm-membership-records.md` §3.4). A row moves to [members] once the owner's poll picks up
     * the acceptance and writes the member's row (RO D7). Owner-side only.
     */
    val invited: List<InvitationModel> = emptyList(),
    /**
     * Contact fingerprint → that contact's name, so an invited row and a member row (whose own display name
     * is empty by default — pseudonymous, GR D5) both show who it is.
     */
    val contactNames: Map<String, String> = emptyMap(),
    /**
     * Contact key fingerprint → that contact's `personId`, built from the same contacts as [contactNames] (every key of
     * each), so a member or invited row resolves to the person whose name it shows (and so to their photo).
     */
    val contactPersonIds: Map<String, String> = emptyMap(),
    /**
     * `personId` → the photo on the user's own Contacts card for that person (`drive-manage-access-ux.md` §10.4). Only
     * people with a photo are in it; everyone else is drawn as a monogram. Read locally, never from the person.
     */
    val contactPhotos: Map<String, ByteArray> = emptyMap(),
    /**
     * Bumped whenever [contactPhotos] changes content: a cheap change signal for the SwiftUI shell, which caches decoded
     * images and must not compare `KotlinByteArray`s (a per-byte bridged call) to know when to rebuild them.
     */
    val contactPhotosVersion: Int = 0,
    /** Connected, grantable contacts for the grant picker (GR-4). */
    val grantableContacts: List<ContactModel> = emptyList(),
    /** Set when *Invite someone* was tapped — host renders [InviteLinkSheet]. */
    val showInviteSheet: Boolean = false,
    /** Set when *Grant access to a contact* was tapped — host renders the picker. */
    val showGrantPicker: Boolean = false,
    val grantInProgress: Boolean = false,
    /**
     * Why the last grant failed, as catalogue copy. ⚠ Every error on this screen is a key, never a string: a
     * `RepositoryError` turned into one showed users "Unknown(copyKey=…)" (SL-8's D1).
     */
    val grantError: app.tenshu.error.ErrorCopyKey? = null,
    /** The member currently being removed (its row shows progress, GR-6); null when idle. */
    val removingMemberId: String? = null,
    /** Why the last removal failed (GR-6), as catalogue copy. */
    val removeError: app.tenshu.error.ErrorCopyKey? = null,
    /** The person the owner tapped *Remove* on; the host asks before anything happens. */
    val pendingRemoval: PendingMemberRemoval? = null,
    /** Set when an *Awaiting your confirmation* row was tapped — host renders the prompt. */
    val promptInviteId: String? = null,
    /** The folder is being shared into a fresh realm — the first add's prerequisite (§11). */
    val sharing: Boolean = false,
    /** Why sharing the folder failed, when it did, as catalogue copy (an upload still running says so, SL-8's D1). */
    val shareError: app.tenshu.error.ErrorCopyKey? = null,
    /** The first add was blocked for want of storage — host renders the gate dialog. */
    val storageGateBlock: StorageGateDecision? = null,
    /**
     * This folder's *Stop sharing*, when it has one that is not undone (`shared-realm-lifecycle.md` §6.2). The host then
     * shows *Sharing stopped, undo until …* in place of the people list and offers no add.
     */
    val stopped: app.tenshu.drive.data.StoppedShareModel? = null,
    /** *Stop sharing* was tapped: host renders the confirmation naming how many people lose access. */
    val confirmStopSharing: Boolean = false,
    /** A stop or an undo is running. */
    val stopInProgress: Boolean = false,
    /** Why the last stop or undo failed, when it did, as catalogue copy. */
    val stopError: app.tenshu.error.ErrorCopyKey? = null,
) {
    /** The photo for the contact holding key [fingerprint] (a member's or an invitee's), when their card has one. */
    fun photoForKey(fingerprint: String): ByteArray? = contactPersonIds[fingerprint]?.let { contactPhotos[it] }

    /** The photo for the contact [personId] (a grant-picker row), when their card has one. */
    fun photoForPerson(personId: String): ByteArray? = contactPhotos[personId]

    /**
     * What a person's monogram tint is keyed on: their `personId` when the key resolves to one of my contacts (so they
     * keep the colour Contacts gives them), else the key itself. Never the name, which can change.
     */
    fun colorKeyForKey(fingerprint: String): String = contactPersonIds[fingerprint] ?: fingerprint

    /** How many people lose access on a stop: members and people still invited. */
    val peopleWithAccess: Int get() = members.size + invited.size

    /**
     * ⚠ Whether this folder is, sits inside, or contains the camera backup (`shared-realm-lifecycle.md` §3.5): a shared
     * folder stays live, so every photo backed up into it later reaches the people it is shared with. The screen says
     * so before the first share, beside the live-folder notice (threat model T-SR-05).
     */
    val holdsBackups: Boolean
        get() = folderPath == "/" || folderPath == BACKUP_ROOT || folderPath.startsWith("$BACKUP_ROOT/")
}

/**
 * Who a *Remove* tap is about, for the confirmation.
 *
 * @property name the person's name, empty when none is known (the host shows its fallback).
 * @property hasAccepted whether they joined. Someone still invited has received nothing, so the
 *   two cases need different wording.
 */
data class PendingMemberRemoval(
    val memberId: String,
    val name: String,
    val hasAccepted: Boolean,
)
