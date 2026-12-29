package org.tenshu.sync.relay.routing

import org.tenshu.core.common.RelayRefusal
import org.tenshu.core.common.security.Ed25519Backend
import org.tenshu.core.common.util.HlcStamp
import org.tenshu.sync.relay.PairingResponseInbox.PendingRegistration
import org.tenshu.sync.relay.auth.DeviceRegistry
import org.tenshu.sync.relay.mailbox.AdmissionRevocationRegistry
import org.tenshu.sync.relay.mailbox.RealmRegistry

/**
 * What a queued pairing admission may do to a device's **admission stamp** — the value a removal is
 * ordered against (`DeviceRegistry.revokeIfNotStale`, `DeviceRevocation`). Threat model T-K-02,
 * *Amended 2026-11-25*, and T-DA-07.
 *
 * ⚠⚠ **A delegated (A33) admission never moves the stamp of a device that is already registered** —
 * neither while it is queued ([queuedAdmissionStamp]) nor when it is delivered
 * ([applyQueuedRegistration]). A removal authored before the stamp is stale, and any member device
 * holding an A33 chain can post an admission. Without this rule two member devices that kept admitting
 * each other (and, before `DelegationOutcome.SELF_ADMISSION`, one device admitting itself) pushed
 * their stamps past every removal authored before the latest refresh: the relay answered
 * `applied: false`, which the remover's client reads as "superseded" and does not resend.
 *
 * An **A1-signed** admission (no chain) is exempt: per-device revocation is already meaningless
 * against the master identity's holder (T-K-04). So is a delegated admission of a device the relay
 * does **not** hold — that is the case the stamp exists for (a returning device with an older removal
 * still in flight), and such a device has no access to defend.
 *
 * ⚠ Accepted consequence: re-pairing a still-registered device through another member no longer
 * supersedes a removal of it that was authored earlier and delivered later. That removal applies, as
 * it would have had it arrived on time (a removed identity never returns, F2′).
 */
private fun isStampFrozenFor(registration: PendingRegistration, isRegistered: Boolean): Boolean =
    registration.admissionCertChain != null && isRegistered

/**
 * The newest stamp among [queued] — the admissions of one device posted but not yet fetched — that
 * orders a removal of it, or null.
 *
 * Two kinds of queued admission order nothing:
 *  - a delegated one while the device [isRegistered] (the rule above);
 *  - one that is not [stillDeliverable] — its approver was removed or revoked since the post, or the
 *    device itself was removed. The stamp protects an admission that is about to land; one that will
 *    be refused at delivery protects nothing, and honouring it would report a removal as superseded
 *    by an admission that never happens.
 */
internal fun queuedAdmissionStamp(
    queued: List<PendingRegistration>,
    isRegistered: Boolean,
    stillDeliverable: (PendingRegistration) -> Boolean,
): HlcStamp? = queued
    .filter { !isStampFrozenFor(it, isRegistered) }
    .filter { it.admittedAt != null }
    .sortedByDescending { it.admittedAt }
    // ⚠ Newest first and no further: each question can cost a chain of signature checks, and a realm can queue hundreds.
    .firstOrNull(stillDeliverable)
    ?.admittedAt

/**
 * Whether the fetch routes would still apply [registration]: its chain still admits
 * ([queuedChainStillAdmits]) and its device is not in the removal ledger — the two delivery-time
 * refusals of `POST /sync/pairing/response/peek` and `GET /sync/pairing/offer-response`.
 */
internal fun queuedRegistrationIsDeliverable(
    registration: PendingRegistration,
    realmStore: RealmRegistry,
    admissionRevocationStore: AdmissionRevocationRegistry,
    ed25519: Ed25519Backend,
    knownDevices: DeviceRegistry,
): Boolean =
    !knownDevices.wasRemoved(registration.ownerId, registration.deviceId) &&
        queuedChainStillAdmits(
            registration,
            realmStore,
            admissionRevocationStore,
            ed25519,
            isRegisteredDevice = { knownDevices.getPublicKey(registration.ownerId, it) != null },
            isRemovedDevice = { knownDevices.wasRemoved(registration.ownerId, it) },
        )

/**
 * Applies a queued registration at delivery, after the route's own refusals.
 *
 * ⚠⚠ A delegated admission of an already-registered device writes **nothing** (the rule above). The
 * device id is derived from its key (`RegistrationInputRules.isKeyDerivedDeviceId`), so the key on
 * record is already the queued one and only the stamp would have changed. Every other delivery
 * registers as before, which also refreshes the stamp; idempotent across re-fetches.
 *
 * ⚠⚠ Answers false when the device was removed while this ran: the route asked before, and a removal landing in between
 * found nothing registered to take away. It is asked again after the write, so one of the two always sees the other.
 */
internal fun applyQueuedRegistration(knownDevices: DeviceRegistry, registration: PendingRegistration): Boolean {
    val isRegistered = knownDevices.getPublicKey(registration.ownerId, registration.deviceId) != null
    if (isStampFrozenFor(registration, isRegistered)) return true
    knownDevices.register(
        registration.ownerId,
        registration.deviceId,
        registration.publicKey,
        admittedAt = registration.admittedAt,
    )
    if (!knownDevices.wasRemoved(registration.ownerId, registration.deviceId)) return true
    knownDevices.revoke(registration.ownerId, registration.deviceId)
    return false
}

internal val deviceRemovedBody = RelayRefusal.body(
    RelayRefusal.DEVICE_REMOVED,
    "This device was removed from the realm and cannot rejoin under the same identity",
)
