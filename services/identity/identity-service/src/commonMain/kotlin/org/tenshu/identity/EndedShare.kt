package org.tenshu.identity

import org.tenshu.core.Composite
import org.tenshu.core.TBoolean
import org.tenshu.core.TByteArray
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.entity.StringDataIdProviderSchema
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.boolean
import org.tenshu.core.schema.byteArray
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.string
import org.tenshu.core.schema.stringDataId
import org.tenshu.core.schema.timestamp
import org.tenshu.core.time.UnixInstant

/**
 * This device's record that its access to a shared folder ended (`shared-realm-lifecycle.md` §5.3): the
 * journal of the cleanup and the notice the app shows.
 *
 * ⚠⚠ **Not `Syncable`.** Each device deletes its own copy, so each needs its own journal: a row shared
 * between devices could be cleared by one while another is halfway through. A device learns of the end
 * from a signed record. No device emits tombstones for an end; one that arrives anyway (a personal data reset)
 * is followed.
 *
 * ⚠ It stops the realm coming back only while the stored member key is still [endedAuthority], or gone.
 * A newer key is a re-invitation, which this row must never cancel.
 */
interface EndedShare : Composite {

    override val schema: CompositeSchema get() = Schema

    val realmId: TString get() = getField(Fields.REALM_ID)

    /** The folder's name when access ended, for the notice. Empty if it never synced. */
    val name: TString get() = getField(Fields.NAME)

    /** One of [Reason]. An app shows an unknown reason as [Reason.REMOVED]. */
    val reason: TString get() = getField(Fields.REASON)

    val endedAt: UnixInstant get() = getField(Fields.ENDED_AT)

    /** The member key whose access ended. Kept in the proxy: an app has no use for it. */
    val endedAuthority: TByteArray get() = getField(Fields.ENDED_AUTHORITY)

    /**
     * When the owner signed the revocation, by the owner's clock, or `0` when this device only followed a
     * tombstone. ⚠ A grant signed before it is a leftover double grant, never a new invitation.
     */
    val revokedAt: UnixInstant get() = getField(Fields.REVOKED_AT)

    /**
     * This device read the signed record itself, rather than following a tombstone. ⚠⚠ Neither kind emits
     * tombstones: the rows are keyed by realm id alone, so one would also delete a newer invitation.
     */
    val learnedFromRecord: TBoolean get() = getField(Fields.LEARNED_FROM_RECORD)

    /** Every cleanup step finished. Until then the next start resumes it, and the notice stays back. */
    val cleanedUp: TBoolean get() = getField(Fields.CLEANED_UP)

    /**
     * The user has read the notice. ⚠⚠ The row stays: it is what rejects a grant the owner signed before the
     * revocation, and a stale one can still be cached as a card on this device.
     */
    val dismissed: TBoolean get() = getField(Fields.DISMISSED)

    companion object {
        const val ID = "tenshu/identity/endedShare"

        val DataIdProviderSchema: StringDataIdProviderSchema = stringDataId(
            id = "$ID/dataIdProvider",
            fieldRef = Fields.REALM_ID,
        )

        val Schema: CompositeSchema = composite(
            id = ID,
            traits = listOf(DataIdProviderSchema),
            fields = {
                string(Fields.REALM_ID)
                string(Fields.NAME)
                string(Fields.REASON)
                timestamp(Fields.ENDED_AT)
                byteArray(Fields.ENDED_AUTHORITY)
                timestamp(Fields.REVOKED_AT)
                boolean(Fields.LEARNED_FROM_RECORD)
                boolean(Fields.CLEANED_UP)
                boolean(Fields.DISMISSED)
            },
        )

        fun create(
            context: TContext,
            realmId: String,
            name: String,
            reason: String,
            endedAt: Long,
            endedAuthority: ByteArray,
            revokedAt: Long,
            learnedFromRecord: Boolean,
            cleanedUp: Boolean,
            dismissed: Boolean = false,
        ): EndedShare = context.create(
            type = ID,
            fields = listOf(
                realmId, name, reason, endedAt, endedAuthority, revokedAt, learnedFromRecord, cleanedUp, dismissed,
            ),
        )
    }

    object Reason {
        /** The owner removed this member. */
        const val REMOVED = "removed"

        /** The owner stopped sharing the folder (§6.2). [revokedAt] then holds the signed deletion's time. */
        const val STOPPED = "stopped"

        /** This member left (§6.1). */
        const val LEFT = "left"

        /**
         * The owner's account closed and the relay erased the folder; this member chose *Remove from this device*
         * (§7.2, SL-7). Written already dismissed: the user just did it, so no notice is shown.
         */
        const val UNAVAILABLE = "unavailable"
    }

    object Fields {
        const val REALM_ID = "$ID/realmId"
        const val NAME = "$ID/name"
        const val REASON = "$ID/reason"
        const val ENDED_AT = "$ID/endedAt"
        const val ENDED_AUTHORITY = "$ID/endedAuthority"
        const val REVOKED_AT = "$ID/revokedAt"
        const val LEARNED_FROM_RECORD = "$ID/learnedFromRecord"
        const val CLEANED_UP = "$ID/cleanedUp"
        const val DISMISSED = "$ID/dismissed"
    }
}
