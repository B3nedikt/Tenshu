package org.tenshu.sync.relay.routing

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import org.tenshu.sync.relay.auth.DeviceRegistry
import org.tenshu.sync.relay.mailbox.MembershipRegistry
import org.tenshu.sync.relay.storage.DiskFloor

/**
 * How many devices a realm may have registered (threat model T-R-19).
 *
 * Every registered device adds a signed tip to every other device's `/sync/changes` and `/sync/log` reply, and is one
 * more acknowledgement the tombstone GC waits for. The ids and keys are the registrant's to mint, so without a cap one
 * member of a shared folder could slow every other member's sync and stop its tombstones from ever being collected.
 *
 * ⚠ Both figures are far above any real use: they stop a flood, not a family.
 *
 * ⚠⚠ Both checks also refuse a **new** device under half the [DiskFloor]. A cap alone bounds nothing here: a removal makes
 * room again and leaves a ledger row for ever, so admit-and-remove in a realm of one's own would use up what the floor
 * keeps free.
 */
internal const val MAX_OWNER_DEVICES_PER_REALM: Int = 1_000

/** Registered devices one member authority may hold in one shared realm. */
internal const val MAX_DEVICES_PER_MEMBER: Int = 100

/** The `error` code of the `429` both caps answer. */
internal const val TOO_MANY_DEVICES_ERROR: String = "too_many_devices"

/**
 * Answers `429` and returns true when [deviceId] is new to the realm and its owner already has
 * [MAX_OWNER_DEVICES_PER_REALM]. ⚠ A registered device always passes: re-admission is how a device recovers. ⚠⚠ Not for a
 * recovery claim, which the owner must be able to make in a realm someone else has filled.
 * ⚠⚠ Member devices do not count, or a member could fill the realm and lock its owner out of adding a phone.
 */
internal suspend fun refuseOwnerDeviceFlood(
    call: ApplicationCall,
    ownerId: String,
    deviceId: String,
    knownDevices: DeviceRegistry,
    membership: MembershipRegistry,
    diskFloor: DiskFloor?,
): Boolean {
    if (knownDevices.getPublicKey(ownerId, deviceId) != null) return false
    if (refuseNewRowUnderDiskFloor(call, diskFloor)) return true
    val registered = knownDevices.deviceIds(ownerId)
    if (registered.size < MAX_OWNER_DEVICES_PER_REALM) return false
    if ((registered - membership.memberDevices(ownerId)).size < MAX_OWNER_DEVICES_PER_REALM) return false
    call.respond(HttpStatusCode.TooManyRequests, mapOf("error" to TOO_MANY_DEVICES_ERROR))
    return true
}

/**
 * The member half, for a device that is not registered yet: only devices still registered count, so one that left makes
 * room for its successor.
 */
internal suspend fun refuseMemberDeviceFlood(
    call: ApplicationCall,
    realmId: String,
    memberAuthorityPublicKey: ByteArray,
    knownDevices: DeviceRegistry,
    membership: MembershipRegistry,
    diskFloor: DiskFloor?,
): Boolean {
    if (refuseNewRowUnderDiskFloor(call, diskFloor)) return true
    val admitted = membership.admittedDevices(realmId, memberAuthorityPublicKey)
    if (admitted.size < MAX_DEVICES_PER_MEMBER) return false
    if ((admitted intersect knownDevices.deviceIds(realmId)).size < MAX_DEVICES_PER_MEMBER) return false
    call.respond(HttpStatusCode.TooManyRequests, mapOf("error" to TOO_MANY_DEVICES_ERROR))
    return true
}
