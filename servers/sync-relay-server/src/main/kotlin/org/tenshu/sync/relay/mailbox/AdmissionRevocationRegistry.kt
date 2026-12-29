package org.tenshu.sync.relay.mailbox

/**
 * Relay-side durable state for delegated device-admission authority
 * (`docs/proposals/delegated-device-admission-authority.md` §5, P2): the
 * per-owner **admission revocation list** that the chain-verified
 * `POST /sync/pairing/response` path checks — a revoked device's A33 capability
 * (and every chain running through it) stops admitting.
 *
 * Storage SPI (`sync-relay-persistence.md` pattern). Two backends:
 *   - [AdmissionRevocationStore] — in-memory; default + test backend.
 *   - `org.tenshu.sync.relay.storage.SqliteAdmissionRevocationStore` — durable.
 *
 * **Durability matters here** (the `member_revocation` posture, not the
 * ephemeral-mailbox one): losing the list on restart would silently restore a
 * revoked device's power to admit. Zero-trust (House Rule #1): every column is
 * an opaque id, an epoch, or a master-signed token — no plaintext, no realm key.
 */
interface AdmissionRevocationRegistry : OwnerScopedStore {

    /** One realm-master-signed revocation of a device's admission capability (A33). */
    data class RevocationRecord(
        val ownerId: String,
        val deviceId: String,
        val epoch: Long,
        val revokedAt: Long,
        val signature: ByteArray,
        /**
         * The A33 capability key this revocation names (F1′) — **required** since F5b
         * (`admission-revocation-names-the-capability.md` §7g); the keyless device-at-an-epoch form
         * is gone. ⚠ House Rule #1 is unaffected — a public key the relay already sees in every
         * admission chain, stored opaquely and never used to mint anything.
         */
        val deviceA33PublicKey: ByteArray,
    )

    /**
     * Record a master-signed revocation. The caller verifies the master
     * signature against the realm's `masterPublicKey` **before** appending;
     * the store is a plain ledger.
     *
     * ⚠ One row per device and key, the newest: posting the same revocation again adds nothing. Nothing is ever
     * removed otherwise, and any one of them refuses the key.
     *
     * Answers `false`, having stored nothing, when the realm already has [maxOnRecord] others: the signer
     * picks the key, and the relay creates a realm for anybody (T-R-19).
     */
    fun appendRevocation(record: RevocationRecord, maxOnRecord: Int = MAX_REVOCATIONS_PER_REALM): Boolean

    /** The revocation list for [ownerId]'s realm (empty if none). */
    fun revocations(ownerId: String): List<RevocationRecord>

    /** The revocations that name [deviceId]. ⚠ What an admission asks, so that a realm's whole list is never read for one. */
    fun revocationsOf(ownerId: String, deviceId: String): List<RevocationRecord>

    /** Total revocation records held (test/diagnostics hook). */
    fun recordCount(): Int
}

/** Revocations of one kind a realm may have on record: each one names a key, and no real realm has had so many. */
internal const val MAX_REVOCATIONS_PER_REALM: Int = 10_000

/**
 * The same for every list of removals and revocations, while the disk has less than half its floor free. ⚠⚠ Not zero: an
 * installed app sends its removals in order and stops at the first `507`, so one the relay never had must not hold up the
 * removal of a stolen phone behind it, and a revocation of an admission key is sent once.
 */
internal const val MAX_REVOCATIONS_UNDER_HALF_THE_FLOOR: Int = 256
