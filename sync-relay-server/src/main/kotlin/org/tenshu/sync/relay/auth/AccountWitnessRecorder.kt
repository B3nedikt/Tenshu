package org.tenshu.sync.relay.auth

import org.tenshu.core.common.security.EntitlementTokenClaims
import org.tenshu.sync.relay.mailbox.AccountWitnessRegistry

/**
 * Records that a device authenticated as [observe]'s `ownerId` used a commerce account (threat model
 * T-CB-15). What a record is worth is decided at closure, by `AccountClosureReclaimer`: the device
 * must still be admitted, and a realm that has ever had members is never erased this way.
 */
class AccountWitnessRecorder(private val witnesses: AccountWitnessRegistry) {
    fun observe(ownerId: String, deviceId: String?, claims: EntitlementTokenClaims) {
        val witness = claims.accountWitness ?: return
        if (claims.ownerId != ownerId || deviceId == null) return
        witnesses.record(ownerId, witness, deviceId)
    }
}
