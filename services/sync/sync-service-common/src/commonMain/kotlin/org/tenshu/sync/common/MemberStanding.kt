package org.tenshu.sync.common

import org.tenshu.core.common.security.AccountClosureScope
import org.tenshu.core.common.security.decodeAccountClosureToken

/**
 * The relay's answer to `POST /sync/realm-member/standing` (`shared-realm-lifecycle.md` §5.1, §6.2).
 *
 * ⚠⚠ Nothing here is trusted until [verdictFor] or [verifiedDeletion] has checked it on this device: the relay
 * only hands back what it stores, and what follows a valid record deletes the member's copy.
 */
class MemberStanding(
    val masterPublicKey: ByteArray?,
    val revocation: MembershipRevocation?,
    val erased: Boolean,
    /** The owner's *Stop sharing* record, while it stands (a cancelled one is not served). */
    val realmDeletion: RealmDeletion? = null,
    /** When the hold ends and the realm is erased, by the relay's clock. Advisory: it signs nothing. */
    val erasesAt: Long? = null,
    /**
     * The newest stop an owner cancelled, served only to a caller that named the realm's master key. Advisory, like
     * [erasesAt]: an owner device that believes it falsely tries a write and is refused again.
     */
    val cancelledThrough: Long? = null,
    /**
     * SL-7 (`shared-realm-lifecycle.md` §7.2): the commerce-signed closure record of the account that paid for this
     * shared realm, as the relay holds it. ⚠⚠ Untrusted until [verifiedClosure] has checked it against the A29 key.
     */
    val accountClosure: String? = null,
    /** When the relay says it erases the realm on [accountClosure]. Advisory: it signs nothing. */
    val closureErasesAt: Long? = null,
    /**
     * SL-7: the relay holds nothing for this realm any more. ⚠⚠ Unsigned: a device may offer to remove its copy on it,
     * and never removes it by itself (decision 12.4, R6). A hostile relay can say it; it then costs a false notice.
     */
    val realmErased: Boolean = false,
) {
    /** A shared-realm closure record that verified here (`shared-realm-lifecycle.md` §7.2). */
    class VerifiedClosure(
        /** When commerce closed the paying account, by commerce's clock. */
        val closedAt: Long,
        /** When the folder stops being available: the relay's word if it is not before [closedAt], else 30 days on. */
        val erasesAt: Long,
        /** When the record itself expires (its `exp`). ⚠ Past it the notice says nothing: commerce re-posts a live one. */
        val expiresAt: Long = Long.MAX_VALUE,
    )

    /**
     * [accountClosure], if it is a current shared-realm closure record for [realmId] signed by one of
     * [trustedIssuerKeys] (the A29 trust anchor); otherwise `null`. ⚠⚠ An expired record is nothing: commerce stops
     * re-posting it when the account reopens, and that is how a reopened share stops showing an end date.
     */
    fun verifiedClosure(
        realmId: String,
        nowMs: Long,
        trustedIssuerKeys: List<ByteArray>,
        verify: (publicKey: ByteArray, message: ByteArray, signature: ByteArray) -> Boolean,
    ): VerifiedClosure? {
        val token = accountClosure ?: return null
        val claims = runCatching {
            decodeAccountClosureToken(token, nowMs / 1_000) { _, message, signature ->
                trustedIssuerKeys.any { key -> runCatching { verify(key, message, signature) }.getOrDefault(false) }
            }
        }.getOrNull() ?: return null
        if (claims.ownerId != realmId) return null
        // ⚠ Only the members' notice of a shared-realm closure. A personal realm's closure says nothing about a share, and
        // the relay never serves the actionable record (it erases); an unknown scope is not one this device knows.
        if (claims.scope != AccountClosureScope.SHARED_REALM_NOTICE) return null
        val closedAtMs = claims.closedAtSec * 1_000
        val erasesAt = closureErasesAt?.takeIf { it >= closedAtMs } ?: (closedAtMs + DEFAULT_CLOSURE_GRACE_MS)
        return VerifiedClosure(closedAt = closedAtMs, erasesAt = erasesAt, expiresAt = claims.expiresAtSec * 1_000)
    }

    companion object {
        /** The relay's default grace after a closure, for a record that came without the relay's own time. */
        const val DEFAULT_CLOSURE_GRACE_MS: Long = 30L * 24 * 60 * 60 * 1000
    }

    enum class Verdict {
        /** The realm's own master signed the revocation of exactly this member key. */
        REVOKED,

        /** The realm's own master stopped the share after this member key was granted (§6.2). */
        STOPPED,

        /** The relay holds no record for this key. */
        NOTHING,

        /** A record that does not verify. Treated as [NOTHING], and counted. */
        FORGED,
    }

    /**
     * What this answer says about the member key [memberAuthorityPublicKey], granted at [capabilityIssuedAt].
     *
     * ⚠⚠ A deletion ends access only if it is **newer than this key's capability** (§5.1 rule 4). The owner
     * revokes everyone and rotates on a cancel, and the relay refuses any capability issued at or before the
     * cancelled deletion, so a later invitation is always newer: a deletion replayed from before a cancel must not
     * end it. A revocation wins over a deletion, so the notice says what happened first to this key.
     */
    fun verdictFor(
        realmId: String,
        memberAuthorityPublicKey: ByteArray,
        verify: (publicKey: ByteArray, message: ByteArray, signature: ByteArray) -> Boolean,
        ownerIdOf: (masterPublicKey: ByteArray) -> String,
        capabilityIssuedAt: Long? = null,
    ): Verdict {
        val record = revocation
        if (record != null) {
            val master = masterPublicKey ?: return Verdict.FORGED
            if (ownerIdOf(master) != realmId) return Verdict.FORGED
            if (record.realmId != realmId) return Verdict.FORGED
            if (!record.memberAuthorityPublicKey.contentEquals(memberAuthorityPublicKey)) return Verdict.FORGED
            val genuine = runCatching { verify(master, record.signedMessage(), record.signature) }.getOrDefault(false)
            return if (genuine) Verdict.REVOKED else Verdict.FORGED
        }
        if (realmDeletion == null) return Verdict.NOTHING
        val deletion = verifiedDeletion(realmId, verify, ownerIdOf) ?: return Verdict.FORGED
        // No capability time known: the caller cannot tell a replay from a current stop, so nothing is deleted.
        val issuedAt = capabilityIssuedAt ?: return Verdict.NOTHING
        return if (deletion.deletedAt >= issuedAt) Verdict.STOPPED else Verdict.NOTHING
    }

    /** The [realmDeletion], if the realm's own master signed it for [realmId]; otherwise `null`. */
    fun verifiedDeletion(
        realmId: String,
        verify: (publicKey: ByteArray, message: ByteArray, signature: ByteArray) -> Boolean,
        ownerIdOf: (masterPublicKey: ByteArray) -> String,
    ): RealmDeletion? {
        val deletion = realmDeletion ?: return null
        val master = masterPublicKey ?: return null
        if (deletion.realmId != realmId) return null
        return deletion.takeIf { it.isSignedBy(master, verify, ownerIdOf) }
    }
}
