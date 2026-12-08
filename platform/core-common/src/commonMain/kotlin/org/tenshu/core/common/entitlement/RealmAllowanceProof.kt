package org.tenshu.core.common.entitlement

import org.tenshu.core.common.util.sha256

/**
 * What a shared realm's owner signs with the realm master key (A1) to ask commerce for that realm's
 * storage allowance (`commerce-billing-plane.md` §10).
 *
 * ⚠⚠ Bound to the commerce session, by hash, so a captured proof cannot charge another account or
 * move the realm onto one. The realm id is `sha256(masterPublicKey)`, so commerce checks control of
 * the realm from this signature alone and never has to ask the relay about it.
 *
 * Commerce keeps the proof it accepted, with the session's **hash** in place of the token
 * ([messageForSessionHash]), and hands it to the relay in a shared-realm closure record
 * (`shared-realm-lifecycle.md` §7.2): the relay checks the same signature against the realm's stored key.
 */
object RealmAllowanceProof {
    private const val DOMAIN = "tenshu-realm-allowance-v1"

    /** How far `issuedAtMs` may sit from the issuer's clock, in either direction. */
    const val MAX_CLOCK_SKEW_MS: Long = 5L * 60L * 1_000L

    fun message(realmId: String, sessionToken: String, requestedBytes: Long, issuedAtMs: Long): ByteArray =
        messageForSessionHash(realmId, sessionHash(sessionToken), requestedBytes, issuedAtMs)

    /** The signed bytes, rebuilt from a stored proof that kept only the session's [sessionHash]. */
    fun messageForSessionHash(realmId: String, sessionHash: String, requestedBytes: Long, issuedAtMs: Long): ByteArray =
        "$DOMAIN\n$realmId\n$sessionHash\n$requestedBytes\n$issuedAtMs".encodeToByteArray()

    /** The hash that stands in for the session token in a stored proof. */
    @OptIn(ExperimentalStdlibApi::class)
    fun sessionHash(sessionToken: String): String = sha256(sessionToken.encodeToByteArray()).toHexString()
}

/**
 * A [RealmAllowanceProof] commerce accepted and kept: everything the realm master signed, with the session's hash in
 * place of the token. Public material only.
 *
 * ⚠⚠ It is the evidence that lets a closure erase a **shared** realm (`shared-realm-lifecycle.md` §7.2): a stranger
 * cannot produce it, and a member holds no master key. [verifies] checks it against a key the verifier already holds
 * for the realm (the relay's stored one), never against [masterPublicKey] alone.
 */
class RealmMasterProof(
    val masterPublicKey: ByteArray,
    val signature: ByteArray,
    val sessionHash: String,
    val requestedBytes: Long,
    val issuedAtMs: Long,
) {
    fun message(realmId: String): ByteArray =
        RealmAllowanceProof.messageForSessionHash(realmId, sessionHash, requestedBytes, issuedAtMs)

    /**
     * Whether [storedMasterPublicKey], the realm's own key as the verifier holds it, signed this proof for [realmId].
     * ⚠ The key this proof names must be that same key: a proof by any other key says nothing about the realm.
     */
    fun verifies(
        realmId: String,
        storedMasterPublicKey: ByteArray,
        verify: (publicKey: ByteArray, message: ByteArray, signature: ByteArray) -> Boolean,
    ): Boolean = masterPublicKey.contentEquals(storedMasterPublicKey) &&
        runCatching { verify(storedMasterPublicKey, message(realmId), signature) }.getOrDefault(false)

    override fun equals(other: Any?): Boolean = other is RealmMasterProof &&
        masterPublicKey.contentEquals(other.masterPublicKey) && signature.contentEquals(other.signature) &&
        sessionHash == other.sessionHash && requestedBytes == other.requestedBytes && issuedAtMs == other.issuedAtMs

    override fun hashCode(): Int =
        ((masterPublicKey.contentHashCode() * 31 + signature.contentHashCode()) * 31 + sessionHash.hashCode()) * 31 +
            requestedBytes.hashCode() * 17 + issuedAtMs.hashCode()

    override fun toString(): String = "RealmMasterProof(issuedAtMs=$issuedAtMs, requestedBytes=$requestedBytes)"
}
