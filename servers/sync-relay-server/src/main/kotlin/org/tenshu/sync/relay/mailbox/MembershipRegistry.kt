package org.tenshu.sync.relay.mailbox

/**
 * Relay-side durable state for cross-user shared-realm membership
 * (`docs/proposals/shared-realm-membership-grant.md` §4, D1/D6):
 *
 * - a per-realm **revocation list** (append-only) the admit path checks, and
 * - the **admitted-device associations** `(realmId, memberAuthorityPub) →
 *   deviceIds` recorded at admit time so a revocation can purge exactly the
 *   right device registrations from `KnownDevicesStore`.
 *
 * Storage SPI (`sync-relay-persistence.md` pattern). Two backends:
 *   - [MembershipStore] — in-memory; default + test backend.
 *   - `org.tenshu.sync.relay.storage.SqliteMembershipStore` — durable.
 *
 * **Durability matters here** unlike the ephemeral grant mailbox: losing the
 * revocation list on restart would silently re-admit a revoked member's
 * devices. Zero-trust (House Rule #1): every column is a public key, an opaque
 * id, or a master-signed token — no plaintext, no realm key.
 */
interface MembershipRegistry : OwnerScopedStore {

    /** One realm-master-signed revocation of a member authority (A26). */
    data class RevocationRecord(
        val realmId: String,
        val memberAuthorityPublicKey: ByteArray,
        val epoch: Long,
        val revokedAt: Long,
        val signature: ByteArray,
    )

    /**
     * Record that a device with id [deviceId] was admitted under member
     * authority [memberAuthorityPublicKey] for realm [realmId] — so a later
     * revocation of that authority can purge it. Idempotent.
     */
    fun recordAdmission(realmId: String, memberAuthorityPublicKey: ByteArray, deviceId: String)

    /**
     * Record the `issuedAt` of the master-signed capability [memberAuthorityPublicKey] was admitted under
     * (`shared-realm-lifecycle.md` §6.2). Keeps the newest per authority; cleared with its admissions.
     */
    fun recordAdmittedCapability(realmId: String, memberAuthorityPublicKey: ByteArray, issuedAt: Long) = Unit

    /**
     * The newest capability `issuedAt` of any member **currently** admitted to [realmId], or `null`. ⚠⚠ A stop must be
     * newer than this: a member's app ends only on a deletion newer than its own capability, so a stop signed by an
     * owner device whose clock is behind, or that has not synced a grant yet, would be ignored by that member.
     *
     * ⚠⚠ A member admitted with no recorded capability — by a relay image older than the floor, before the migration
     * that added it or during a rollback — counts as issued at [unknownAt] (Codex). It is pinned the first time it is
     * asked, so the answer stays stable and a stop the caller re-signs past it is accepted.
     */
    fun newestAdmittedCapability(realmId: String, unknownAt: Long): Long? = null

    /** Device ids admitted under `(realmId, memberAuthorityPublicKey)`. */
    fun admittedDevices(realmId: String, memberAuthorityPublicKey: ByteArray): Set<String>

    /**
     * Whether [deviceId] was admitted to [realmId] as a **member** device (through
     * `/sync/realm-member/admit`), as opposed to one of the realm owner's own devices.
     * `/sync/push-tombstone` asks this before letting a `Device` tombstone revoke anything:
     * a member device may only revoke itself.
     */
    fun isMemberDevice(realmId: String, deviceId: String): Boolean

    /**
     * Whether [realmId] has ever had a member: an admission **or** a revocation. ⚠⚠ Both, because a
     * revoke racing an admit can clear a live member's admission row and leave only its revocation.
     * Account closure asks this, and never erases a realm that answers yes (threat model T-CB-15).
     */
    fun hasMemberHistory(realmId: String): Boolean

    /**
     * Every device admitted to [realmId] under any member authority. *Stop sharing* purges them all
     * (`shared-realm-lifecycle.md` §6.2).
     */
    fun memberDevices(realmId: String): Set<String>

    /** Forget the admission associations for `(realmId, memberAuthorityPublicKey)` (post-purge). */
    fun clearAdmissions(realmId: String, memberAuthorityPublicKey: ByteArray)

    /**
     * Append a master-signed revocation. The caller verifies the master
     * signature against the realm's `masterPublicKey` **before** appending;
     * the store is a plain ledger.
     *
     * Answers `false`, having stored nothing, when the realm already has [maxOnRecord] others: the signer
     * picks the key, and the relay creates a realm for anybody (T-R-19). ⚠⚠ Never for an authority with a device admitted
     * here: a stolen owner device could otherwise fill the list, and the owner could remove nobody from the folder again.
     */
    fun appendRevocation(record: RevocationRecord, maxOnRecord: Int = MAX_REVOCATIONS_PER_REALM): Boolean

    /** The revocation list for [realmId] (empty if none). */
    fun revocations(realmId: String): List<RevocationRecord>

    /**
     * The revocation of one member authority, or null. ⚠ What a route that names an authority asks, rather than
     * filtering [revocations]: `/sync/realm-member/standing` takes no credential, and must not read a whole realm's list.
     */
    fun revocationOf(realmId: String, memberAuthorityPublicKey: ByteArray): RevocationRecord?

    /** Total revocation records held (test/diagnostics hook). */
    fun recordCount(): Int
}
