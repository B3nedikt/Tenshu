package org.tenshu.sync

import org.tenshu.core.Data
import org.tenshu.core.Operation
import org.tenshu.core.TResult
import org.tenshu.core.asTaskInteractor
import org.tenshu.core.core.findOperation
import org.tenshu.core.request.RequestObject
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.string
import org.tenshu.core.schema.toType
import org.tenshu.core.trait.IoOperation
import org.tenshu.core.trait.TerminalOperation

/**
 * Put a folder shared **with** this member into their own Drive, move it, or take it out
 * (`drive-shared-placements.md` §4.5): saves, re-points or deletes the member's `Placement` for [realmId].
 * With [parentPath] and [name] it places the share at `parentPath/name`; with neither it removes the placement,
 * and the share stays in *Shared with me*.
 *
 * ⚠⚠ The member's write, never `mountSharedRealm`'s: that op checks nothing, and a call landing on an **owned**
 * realm re-points the owner's live folder, so the reconciler would publish whatever sits at the new path to every
 * member. This one refuses a realm this device owns, one with no member-role membership, a share whose access
 * ended, and a target inside the Trash, another placement or a shared folder.
 *
 * ⚠ An older Control has no such op and answers unsupported: Drive then shows the actions as unavailable,
 * never as done.
 */
suspend fun SyncService.placeSharedRealm(realmId: String, parentPath: String?, name: String?): TResult<Data?> =
    findOperation<PlaceSharedRealm>(PlaceSharedRealm.ID)
        .placeSharedRealm(realmId, parentPath, name)
        .asTaskInteractor<Data?>()
        .execute()

interface PlaceSharedRealm : Operation {

    fun placeSharedRealm(realmId: String, parentPath: String?, name: String?): RequestObject

    companion object {
        const val ID = "${SyncService.ID}/placeSharedRealm"

        val Schema = operation(
            id = ID,
            receiver = SyncService.Schema.toType(),
            params = {
                string(Params.REALM_ID)
                string(Params.PARENT_PATH, isOptional = true)
                string(Params.NAME, isOptional = true)
            },
            returnType = Data.Schema.toType(),
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val REALM_ID = "$ID/realmId"
        const val PARENT_PATH = "$ID/parentPath"
        const val NAME = "$ID/name"
    }

    /**
     * The refusals an app words on its own (`drive-shared-placements.md` §16): each is an [org.tenshu.core.InvalidParameter]
     * naming the param at fault and a reason, so no new composite and no service bump. ⚠ An older Control throws an untyped
     * failure for all of them, which reaches the app as an internal error: [of] then answers `null`, and the app falls
     * back to its generic sentence.
     */
    object Refusal {
        enum class Kind {
            /** Into the Trash. */
            TRASH,

            /** Inside another shared folder. */
            INSIDE_SHARE,

            /** The name is taken. */
            NAME_TAKEN,

            /** The name is not one a folder can have. */
            BAD_NAME,

            /** The folder it would go in is gone. */
            PARENT_GONE,

            /** Access to the share has ended. */
            ENDED,
        }

        /** The [org.tenshu.core.InvalidParameter] (`name`, `reason`) that carries [kind]. */
        fun carrier(kind: Kind): Pair<String, String> = when (kind) {
            Kind.TRASH -> Params.PARENT_PATH to org.tenshu.core.InvalidParameter.Reasons.PLACE_NOT_ALLOWED
            Kind.INSIDE_SHARE -> Params.PARENT_PATH to org.tenshu.core.InvalidParameter.Reasons.INSIDE_SHARE
            Kind.NAME_TAKEN -> Params.NAME to org.tenshu.core.InvalidParameter.Reasons.TAKEN
            Kind.BAD_NAME -> Params.NAME to org.tenshu.core.InvalidParameter.Reasons.BAD_FORMAT
            Kind.PARENT_GONE -> Params.PARENT_PATH to org.tenshu.core.InvalidParameter.Reasons.GONE
            Kind.ENDED -> Params.REALM_ID to org.tenshu.core.InvalidParameter.Reasons.GONE
        }

        /** Which refusal [error] is, or `null` for any other failure. */
        fun of(error: org.tenshu.core.TError): Kind? {
            if (error !is org.tenshu.core.InvalidParameter) return null
            val carried = error.name.get() to error.reason.get()
            return Kind.entries.firstOrNull { carrier(it) == carried }
        }
    }
}
