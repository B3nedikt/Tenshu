package app.tenshu.drive.ui.screens.shared

import app.tenshu.drive.data.EndedShareModel
import app.tenshu.liststate.ListLoadPhase
import app.tenshu.drive.data.ContactModel
import app.tenshu.drive.data.InboundSharedRealm
import app.tenshu.drive.data.SharedFolderModel
import app.tenshu.drive.data.ShareAvailabilityModel

/**
 * Two-tab layout for the Shared destination
 * (`docs/file-sharing.md`).
 *
 * The *My shares* tab carries two outbound groups: Mode-A link shares
 * ([myShares]) and Mode-B shared folders ([sharedFolders] — realms the user has
 * shared a folder into, `drive-shared-realm-file-model.md` §6 Phase 3d). The
 * [sharedWithMe] (inbound) tab lists the realms shared *with* this member
 * (`role = member`, Phase 3d.2b); tapping one browses it via the shared-realm
 * read ops.
 */
data class SharedScreenUiState(
    val activeTab: Tab = Tab.MY_SHARES,
    val myShares: List<MyShareRow> = emptyList(),
    /**
     * Which of loading / loaded / failed [myShares] is in. ⚠ A failed read used to render as
     * "You haven't shared anything yet" — a claim about what the user has done, made when the
     * read that would know had failed. [sharedFolders] is derived locally and needs no twin.
     */
    val mySharesLoad: ListLoadPhase = ListLoadPhase.LOADING,
    val sharedFolders: List<SharedFolderModel> = emptyList(),
    val sharedWithMe: List<InboundSharedRealm> = emptyList(),
    /** Folders this device lost access to, each with a notice until it is dismissed. */
    val endedShares: List<EndedShareModel> = emptyList(),
    /** Any `ContactInvite` at `REDEEMED` → banner + nav badge (ux doc §2.3). */
    val hasRedeemedInvites: Boolean = false,
    /** Set when the banner was tapped — host renders the completion prompt. */
    val promptInviteId: String? = null,
    /** Invitee-side redemptions resumed on init (ux doc §3.2.4). */
    val resumedRedemptions: List<ResumedRedemption> = emptyList(),
    /** GR-4: connected, grantable contacts for the accept-from-contact picker. */
    val grantableContacts: List<ContactModel> = emptyList(),
    /** Set when *Accept a shared folder* was tapped — host renders the picker. */
    val showAcceptPicker: Boolean = false,
    val acceptInProgress: Boolean = false,
    /** A friendly result of the last accept attempt (e.g. "nothing shared yet"). */
    val acceptMessage: String? = null,
    /**
     * A folder this member accepted, whose owner cannot learn of it yet: that needs an account (the free tier
     * counts). The folder already opens; the card says the owner sees the member as invited until then. The
     * acceptance is retried meanwhile.
     */
    val needsAccountToJoin: Boolean = false,
    /**
     * GR-6: quarantined pending grants the inbound poll discovered — one card each,
     * pending the user's explicit accept/decline. Rendered above the inbound list.
     */
    val pendingGrants: List<PendingGrantCard> = emptyList(),
    /**
     * **Deferred** grant offers: contacts who finished a `SHARE_FOLDER` handshake but were
     * never actually granted the realm behind it (`contacts-app.md` §9.1 alternative).
     *
     * This is the decoupled replacement for the offer that used to be chained onto the
     * completion prompt. Deriving it from synced rows instead of from a modal moment has two
     * consequences worth knowing: the offer survives the user dismissing the prompt, closing
     * the app, or completing the handshake on a different device — and it is what lets the
     * completion prompt go back to being pure UI over synced rows + one op.
     */
    val grantOffers: List<GrantOfferCard> = emptyList(),
    /** The relay did not confirm the last revoke, so that link may still work. */
    val revokeFailed: Boolean = false,
    /** *Leave* was tapped on this folder: host renders the confirmation (`shared-realm-lifecycle.md` §6.1). */
    val pendingLeave: InboundSharedRealm? = null,
    /** The folder being left, while the leave runs. */
    val leavingRealmId: String? = null,
    /** Why the last leave failed, when it did. */
    val leaveError: String? = null,
    /**
     * SL-7 (`shared-realm-lifecycle.md` §7.2): folders shared with me whose owner closed their account, by realm id.
     * Ending ([ShareAvailabilityModel.erasesAt]) or gone ([ShareAvailabilityModel.unavailable]).
     */
    val shareAvailability: Map<String, ShareAvailabilityModel> = emptyMap(),
    /** *Remove from this device* was tapped on this unavailable folder: host renders the confirmation. */
    val pendingRemoval: InboundSharedRealm? = null,
    /** The folder whose copy is being removed, while it runs. */
    val removingRealmId: String? = null,
    /** Why the last removal failed, when it did. */
    val removeError: String? = null,
    /**
     * The sheet after an accept succeeds: *Add 'Trip' to My Drive?* (`drive-shared-placements.md` §4.2). The same
     * choice stays on the folder's row in *Shared with me*, so *Not now* loses nothing.
     */
    val addToDriveOffer: AddToDriveOffer? = null,
    /** The folders being added to or taken out of Files, while that runs (one at a time, the rest queued). */
    val placingRealmIds: Set<String> = emptySet(),
    /**
     * Folders the user added before their name had synced in (§4.2): each is put in My Drive as soon as its name
     * arrives, and shows as being added meanwhile.
     */
    val addWhenNamed: Set<String> = emptySet(),
    /** The error copy key of the last failed *Add to My Drive* / *Remove from My Drive*, when one failed. */
    val placementError: String? = null,
)

/** The *Add to My Drive?* sheet's subject: [name] is `null` while the folder's name has not synced in yet. */
data class AddToDriveOffer(val realmId: String, val name: String?)

/**
 * One deferred grant offer — *"{name} is connected. Add them to '{label}'?"*.
 *
 * Derived, never remembered: it exists while a `COMPLETED` `SHARE_FOLDER` invite names a
 * grantable contact and an owned shared realm that the contact is **not yet a member of**.
 * Granting therefore makes the card disappear structurally, on every device, with no
 * bookkeeping — which is the property the chained version got for free by being modal.
 *
 * ⚠ *Not now* is the one thing that does **not** converge: see
 * [SharedScreenViewModel.onGrantOfferDismissed].
 */
data class GrantOfferCard(
    val inviteId: String,
    val personId: String,
    val realmId: String,
    /** The folder the invite named — the offer's subject. */
    val label: String,
    /** The contact's petname, or their claimed name if the contact list has not loaded. */
    val name: String,
)

/**
 * One discovered-but-not-accepted grant (GR-6): the grantor's [fingerprint] (the
 * accept/decline key) plus the resolved [grantorName] for display (empty until the
 * contacts load — the card then falls back to a generic label).
 */
data class PendingGrantCard(
    val fingerprint: String,
    val grantorName: String,
)

/**
 * One resumed invitee-side redemption: a waiting row until [ack] lands (then
 * the row renders the terminal copy — success with the inviter's claimed
 * name, declined, or gone).
 */
data class ResumedRedemption(
    val inviteId: String,
    val peerFingerprint: String,
    val ack: app.tenshu.drive.data.InviteAckModel? = null,
)

enum class Tab { SHARED_WITH_ME, MY_SHARES }

/** One row in *My shares*. P1b fills the fields by projecting `Share`. */
data class MyShareRow(
    val shareId: String,
    val filePath: String,
    val fileName: String,
    val createdAtMillis: Long,
    val expiresAtMillis: Long? = null,
    val maxOpens: Int? = null,
    val opensSoFar: Int = 0,
    val revoked: Boolean = false,
)
