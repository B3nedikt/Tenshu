package org.tenshu.identity

import org.tenshu.core.Composite
import org.tenshu.core.TByteArray
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.entity.StringDataIdProviderSchema
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.byteArray
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.string
import org.tenshu.core.schema.stringDataId
import org.tenshu.core.schema.timestamp
import org.tenshu.core.time.UnixInstant
import org.tenshu.core.trait.SyncStrategy
import org.tenshu.core.trait.Syncable

/**
 * An owner's *Stop sharing* of a realm it owns (`shared-realm-lifecycle.md` §6.2): the master-signed record, and where
 * the 7-day hold stands.
 *
 * ⚠⚠ While a row is [State.isInert] the realm's custody rows (`OwnedRealmMaster`, its membership, retained keys,
 * `GrantedMembership`, `Entitlement`, `Placement`) are **kept and inert**: nothing registers the realm, renews its
 * allowance or runs a grant operation on it. They are what a cancel needs, and the master key cannot be derived again
 * from the recovery phrase. They go, with tombstones, only once the relay says the realm is erased.
 *
 * ⚠ A personal row keyed by the realm id: never `::`, which would route it into the share. `Syncable`, so every owner
 * device stops treating the realm as live; merged by [rank], so a device that has not seen a later step cannot move
 * the stop back. The relay is the truth: each owner device also asks it (`standing`), and a write into a stopped realm
 * is refused there whatever this row says.
 */
interface RealmStop : Composite {

    override val schema: CompositeSchema get() = Schema

    val realmId: TString get() = getField(Fields.REALM_ID)

    /** The signed deletion's time. It names this stop: a cancel quotes it. */
    val deletedAt: UnixInstant get() = getField(Fields.DELETED_AT)

    /** The realm master's signature over `RealmDeletion.message(realmId, deletedAt)`. */
    val signature: TByteArray get() = getField(Fields.SIGNATURE)

    /** When the relay erases the realm unless the stop is cancelled, by the relay's clock. */
    val erasesAt: UnixInstant get() = getField(Fields.ERASES_AT)

    /** One of [State]. Anything else reads as [State.HOLDING]: unknown is never "live". */
    val state: TString get() = getField(Fields.STATE)

    object State {
        /** The relay holds the stop. Access has ended; the bytes are kept until [erasesAt]. */
        const val HOLDING = "holding"

        /** The owner chose *Undo*; the relay has not confirmed it yet. Still stopped. */
        const val CANCELLING = "cancelling"

        /** The relay lifted the hold. ⚠ Still inert until every earlier member is revoked and the key rotated. */
        const val RESTORING = "restoring"

        /** The share is live again. */
        const val CANCELLED = "cancelled"

        /** The relay erased the realm. The custody rows are deleted. */
        const val ERASED = "erased"

        /** Commerce released the allowance, or answered that it never will on this record. Nothing is left to do. */
        const val RELEASED = "released"

        /** The order a stop moves in, for one [deletedAt]. */
        fun rank(state: String?): Int = when (state) {
            CANCELLING -> 1
            RESTORING -> 2
            CANCELLED -> 3
            ERASED -> 4
            RELEASED -> 5
            else -> 0
        }

        /** Whether the realm stays down: everything but [CANCELLED]. */
        fun isInert(state: String?): Boolean = state != CANCELLED

        /** Whether the bytes are gone for good. */
        fun isErased(state: String?): Boolean = state == ERASED || state == RELEASED
    }

    companion object {
        const val ID = "tenshu/identity/realmStop"

        val DataIdProviderSchema: StringDataIdProviderSchema = stringDataId(
            id = "$ID/dataIdProvider",
            fieldRef = Fields.REALM_ID,
        )

        val Schema: CompositeSchema = composite(
            id = ID,
            traits = listOf(DataIdProviderSchema, Syncable(SyncStrategy.Eager)),
            fields = {
                string(Fields.REALM_ID)
                timestamp(Fields.DELETED_AT)
                byteArray(Fields.SIGNATURE)
                timestamp(Fields.ERASES_AT)
                string(Fields.STATE)
            },
        )

        fun create(
            context: TContext,
            realmId: String,
            deletedAt: Long,
            signature: ByteArray,
            erasesAt: Long,
            state: String,
        ): RealmStop = context.create(
            type = ID,
            fields = listOf(realmId, deletedAt, signature, erasesAt, state),
        )

        /**
         * Which of two rows for one realm wins: the newer stop, and for the same stop the later step. A stop made after
         * a cancel is newer by construction (the relay refuses one that is not).
         */
        fun isLater(candidate: RealmStop, than: RealmStop): Boolean {
            val a = candidate.deletedAt.toEpochMilliseconds()
            val b = than.deletedAt.toEpochMilliseconds()
            if (a != b) return a > b
            return State.rank(candidate.state.get()) > State.rank(than.state.get())
        }
    }

    object Fields {
        const val REALM_ID = "$ID/realmId"
        const val DELETED_AT = "$ID/deletedAt"
        const val SIGNATURE = "$ID/signature"
        const val ERASES_AT = "$ID/erasesAt"
        const val STATE = "$ID/state"
    }
}
