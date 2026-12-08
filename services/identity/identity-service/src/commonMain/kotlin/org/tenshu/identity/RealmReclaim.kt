package org.tenshu.identity

import org.tenshu.core.Composite
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.entity.StringDataIdProviderSchema
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.string
import org.tenshu.core.schema.stringDataId
import org.tenshu.core.trait.SyncStrategy
import org.tenshu.core.trait.Syncable

/**
 * Whether a shared realm this account owns reclaims the bytes of deleted files (`shared-realm-lifecycle.md` §4.3):
 * the marker that turns a realm's content edges on **all at once**.
 *
 * ## ⚠⚠ Why all at once
 *
 * The relay frees content once its last edge goes, counting edges per holder. A realm holding one content under a
 * row with an edge and a legacy row without one would free that content when the first row is deleted, and the
 * second row would name bytes that no longer exist. So a realm emits no edge until every row's content is
 * described ([State.WRITING]), and clears no deleted row's `contentId` until every row's edge has landed
 * ([State.COMPLETE]).
 *
 * ⚠ A personal row keyed by the realm id: never `::`, which would route it into the share. `Syncable`, so every
 * owner device reads the same state, and merged by maximum, so a device that has not yet seen a later state can
 * never move it back.
 *
 * ⚠ An older device drops this type as unparseable. Absent means [State.OFF]: no edges, nothing freed.
 */
interface RealmReclaim : Composite {

    override val schema: CompositeSchema get() = Schema

    val realmId: TString get() = getField(Fields.REALM_ID)

    /** One of [State]. Anything else reads as [State.OFF]. */
    val state: TString get() = getField(Fields.STATE)

    object State {
        /** No edges, nothing freed. A realm with any row whose content has no personal source stays here. */
        const val OFF = "off"

        /** Every row's content is described: rows now push their edges. A delete still keeps its `contentId`. */
        const val WRITING = "writing"

        /** Every row's edge landed: a deleted row clears its `contentId`, which is what frees its bytes. */
        const val COMPLETE = "complete"

        /** The order states move in. An unknown state ranks as [OFF]. */
        fun rank(state: String?): Int = when (state) {
            WRITING -> 1
            COMPLETE -> 2
            else -> 0
        }

        /** Whether rows of a realm in [state] push content edges. */
        fun emitsEdges(state: String?): Boolean = rank(state) >= rank(WRITING)
    }

    companion object {
        const val ID = "tenshu/identity/realmReclaim"

        val DataIdProviderSchema: StringDataIdProviderSchema = stringDataId(
            id = "$ID/dataIdProvider",
            fieldRef = Fields.REALM_ID,
        )

        val Schema: CompositeSchema = composite(
            id = ID,
            traits = listOf(DataIdProviderSchema, Syncable(SyncStrategy.Eager)),
            fields = {
                string(Fields.REALM_ID)
                string(Fields.STATE)
            },
        )

        fun create(context: TContext, realmId: String, state: String): RealmReclaim = context.create(
            type = ID,
            fields = listOf(realmId, state),
        )
    }

    object Fields {
        const val REALM_ID = "$ID/realmId"
        const val STATE = "$ID/state"
    }
}
