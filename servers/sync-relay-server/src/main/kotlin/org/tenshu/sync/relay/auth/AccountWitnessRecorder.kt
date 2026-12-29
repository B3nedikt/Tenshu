package org.tenshu.sync.relay.auth

import org.tenshu.core.common.security.EntitlementTokenClaims
import org.tenshu.sync.relay.mailbox.AccountWitnessRegistry

/**
 * Records that a device authenticated as [observe]'s `ownerId` used a commerce account (threat model
 * T-CB-15). What a record is worth is decided at closure, by `AccountClosureReclaimer`: the device
 * must still be admitted, and a realm that has ever had members is never erased this way.
 */
class AccountWitnessRecorder(
    private val witnesses: AccountWitnessRegistry,
    /** Whether [deviceId] is one of [ownerId]'s own devices now ([OwnDevices]), and not a member's. */
    private val isOwnDevice: (ownerId: String, deviceId: String) -> Boolean,
) {
    fun observe(ownerId: String, deviceId: String?, claims: EntitlementTokenClaims) {
        val witness = claims.accountWitness ?: return
        if (claims.ownerId != ownerId || deviceId == null) return
        // ⚠ First, from memory: the device lookup is a database read on every credentialed write.
        if (witnesses.isKnown(ownerId, witness, deviceId)) return
        // ⚠⚠ A member passes every read. Its own account, bound to the share on its word, would mark the share personal
        // (`hasAnyWitness`), and the owner could then neither stop it nor have it erased at closure.
        if (!isOwnDevice(ownerId, deviceId)) return
        witnesses.record(ownerId, witness, deviceId)
    }
}
