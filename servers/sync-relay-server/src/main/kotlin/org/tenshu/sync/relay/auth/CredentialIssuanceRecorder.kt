package org.tenshu.sync.relay.auth

import org.tenshu.sync.relay.mailbox.CredentialIssuanceRegistry

/**
 * Raises an owner's `latest_credential_issued_at` ([CredentialIssuanceRegistry]) when one of its **own** devices
 * presents a valid credential bound to it (`shared-realm-lifecycle.md` §7.4).
 *
 * ⚠⚠ Only a device authenticated as [observe]'s owner counts, and never a member device of a shared realm: a stranger
 * must not be able to hold an erasure. The caller has checked the credential's signature and that it names this owner.
 */
class CredentialIssuanceRecorder(
    private val registry: CredentialIssuanceRegistry,
    /** Whether [deviceId] is a member's device admitted into [ownerId] (a shared realm), rather than its owner's. */
    private val isMemberDevice: (ownerId: String, deviceId: String) -> Boolean,
) {
    fun observe(ownerId: String, deviceId: String?, issuedAtMs: Long) {
        if (deviceId == null) return
        // ⚠ First, from memory: a credential no newer than the value held changes nothing, and the member lookup is a
        // database read on every credentialed write.
        val known = registry.latest(ownerId)
        if (known != null && known >= issuedAtMs) return
        if (isMemberDevice(ownerId, deviceId)) return
        registry.raise(ownerId, issuedAtMs)
    }
}
