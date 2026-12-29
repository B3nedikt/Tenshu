package org.tenshu.sync.relay.auth

import org.tenshu.sync.relay.mailbox.MembershipRegistry

/**
 * Whether a device is one of a realm's **own**, rather than a member's: the question both credential recorders
 * ([AccountWitnessRecorder], [CredentialIssuanceRecorder]) ask before they believe a device about a realm.
 *
 * ⚠⚠ The order matters. `/sync/realm-member/revoke` removes a member's registration first and its admission row after,
 * so a request already in flight can find the row gone and look like an owner's device. Asked in this order, "no
 * admission row because it was cleared" always implies "no longer registered".
 */
class OwnDevices(private val devices: DeviceRegistry, private val membership: MembershipRegistry) {
    fun isOwn(ownerId: String, deviceId: String): Boolean =
        !membership.isMemberDevice(ownerId, deviceId) && devices.getPublicKey(ownerId, deviceId) != null
}
