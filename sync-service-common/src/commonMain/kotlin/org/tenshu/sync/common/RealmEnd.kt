package org.tenshu.sync.common

/**
 * The signed records that end a shared folder (`shared-realm-lifecycle.md` §6, threat model T-GR-07).
 *
 * ```
 * deletion = LP("tenshu-realm-delete-v1")        ‖ LP(realmId) ‖ LP(deletedAt)                       — realm master
 * cancel   = LP("tenshu-realm-delete-cancel-v1") ‖ LP(realmId) ‖ LP(deletedAt)                       — realm master
 * leave    = LP("tenshu-member-leave-v1")         ‖ LP(realmId) ‖ LP(memberAuthorityPub) ‖ LP(leftAt) — member authority (A26)
 * ```
 *
 * ⚠⚠ Every one has its own tag. The realm master also signs capabilities and revocations, and A26 signs device
 * bindings and acceptances: without the tags a [RealmDeletionCancel] would be byte-identical to the
 * [RealmDeletion] it undoes, and posting a cancel would stop the share. Pinned by `RealmEndMessagesTest`.
 */
class RealmDeletion(
    val realmId: String,
    /** When the owner stopped sharing, by the owner's clock. It names this exact stop: a cancel quotes it. */
    val deletedAt: Long,
    val signature: ByteArray,
) {
    fun signedMessage(): ByteArray = message(realmId, deletedAt)

    /** Whether the realm's own master signed this. [masterPublicKey] must hash to [realmId]. */
    fun isSignedBy(
        masterPublicKey: ByteArray,
        verify: (publicKey: ByteArray, message: ByteArray, signature: ByteArray) -> Boolean,
        ownerIdOf: (masterPublicKey: ByteArray) -> String,
    ): Boolean = ownerIdOf(masterPublicKey) == realmId &&
        runCatching { verify(masterPublicKey, signedMessage(), signature) }.getOrDefault(false)

    companion object {
        /** Never reuse for another layout; a new layout gets `-v2`. */
        const val DOMAIN_TAG = "tenshu-realm-delete-v1"

        fun message(realmId: String, deletedAt: Long): ByteArray =
            lengthPrefixedSignedMessage(DOMAIN_TAG, signedField(realmId), signedField(deletedAt))
    }
}

/**
 * Undoes the [RealmDeletion] with the same [deletedAt] during the hold. ⚠⚠ It names that exact deletion: the
 * relay then refuses that record and any older one, or re-posting the deletion `standing` serves would undo
 * the cancel.
 */
class RealmDeletionCancel(
    val realmId: String,
    val deletedAt: Long,
    val signature: ByteArray,
) {
    fun signedMessage(): ByteArray = message(realmId, deletedAt)

    companion object {
        const val DOMAIN_TAG = "tenshu-realm-delete-cancel-v1"

        fun message(realmId: String, deletedAt: Long): ByteArray =
            lengthPrefixedSignedMessage(DOMAIN_TAG, signedField(realmId), signedField(deletedAt))
    }
}

/**
 * A member's notice that it left (§6.1), signed by its member authority and sealed to the owner. The relay
 * never sees it in the clear: it travels in the grant mailbox at the leave address.
 */
object MemberLeave {
    const val DOMAIN_TAG = "tenshu-member-leave-v1"

    fun message(realmId: String, memberAuthorityPublicKey: ByteArray, leftAt: Long): ByteArray =
        lengthPrefixedSignedMessage(DOMAIN_TAG, signedField(realmId), memberAuthorityPublicKey, signedField(leftAt))
}

/**
 * The realm's commerce-signed shared-folder record (`tenshu.drive.shared…`), carried as share evidence for a stop.
 * The relay checks its A29 signature and that it names this realm, and **not** its expiry: a lapsed share must
 * still be stoppable. The six fields are `EntitlementSignature.SignedEntitlement`'s.
 */
class ShareRecordEvidence(
    val ownerId: String,
    val publisherId: String,
    val productId: String,
    val validFrom: Long,
    val validUntil: Long,
    val signature: ByteArray,
)

/** The relay's answer to `POST /sync/realm/delete`. */
sealed interface RealmStopAnswer {
    /** The stop is recorded. Access has ended, and the realm is erased at [erasesAt] unless cancelled. */
    data class Holding(val deletedAt: Long, val erasesAt: Long) : RealmStopAnswer

    /** The hold is over and the realm is erased. Idempotent: every later post answers this. */
    data class Erased(val deletedAt: Long) : RealmStopAnswer

    /**
     * `409`: this deletion, or a newer one, was cancelled, or it is not newer than a current member's capability
     * (`stale_stop`). [cancelledThrough] is the time to sign past.
     */
    data class Cancelled(val cancelledThrough: Long?) : RealmStopAnswer

    /** `403 not_a_share`: the relay holds no evidence this realm was ever shared. */
    data object NotAShare : RealmStopAnswer

    /** Anything else: a refused signature, an unknown realm, a network fault, or a relay without the route. */
    data object Failed : RealmStopAnswer
}

/** The relay's answer to `POST /sync/realm/delete/cancel`. */
enum class RealmStopCancelAnswer {
    /**
     * This request lifted the hold. ⚠⚠ Only the device that gets it restores the share (re-registers, revokes, rotates):
     * a relay older than `cancelledNow` answers it to every repeat too.
     */
    CANCELLED,

    /** The hold was lifted already, by an earlier cancel: another owner device's, or a reply this device lost. */
    ALREADY_CANCELLED,

    /** The hold already ran out (`410`): nothing can be undone. */
    ERASED,

    /** No stop with that time is held (`404`/`409`). */
    NO_SUCH_STOP,

    /** Unknown: a network fault, a refused signature, a relay without the route. Keep the durable retry. */
    FAILED,
}
