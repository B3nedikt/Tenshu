package org.tenshu.sync.relay.mailbox

import java.util.concurrent.ConcurrentHashMap

/**
 * Per owner, `latest_credential_issued_at`: the highest issue time (a token's `iat`, a signed record's `validFrom`, in
 * milliseconds by commerce's clock) of any valid credential for that owner that **one of the owner's own devices**
 * presented, on a write or on `GET /sync/usage` (`shared-realm-lifecycle.md` §7.4).
 *
 * ⚠⚠ It holds every personal closure older than it, contested or not: commerce issues nothing to a closed account, so a credential issued after the
 * closure that the realm's own devices present shows an open account really is in use on this realm. A stranger cannot
 * raise it, because presenting a credential as the realm needs a device the relay admitted to it.
 *
 * Only ever raised. Erased with the owner. One number per owner: no account, no device, no credential (House Rule #1).
 */
interface CredentialIssuanceRegistry : OwnerScopedStore {
    /** Raise [ownerId]'s value to [issuedAtMs] if that is higher. */
    fun raise(ownerId: String, issuedAtMs: Long)

    /** [ownerId]'s value, or `null` when no credential has been recorded for it. */
    fun latest(ownerId: String): Long?
}

class CredentialIssuanceStore : CredentialIssuanceRegistry {
    private val latest = ConcurrentHashMap<String, Long>()

    override fun raise(ownerId: String, issuedAtMs: Long) {
        latest.merge(ownerId, issuedAtMs, ::maxOf)
    }

    override fun latest(ownerId: String): Long? = latest[ownerId]

    override fun eraseOwner(ownerId: String): Int {
        requireErasableOwner(ownerId)
        return if (latest.remove(ownerId) != null) 1 else 0
    }
}
