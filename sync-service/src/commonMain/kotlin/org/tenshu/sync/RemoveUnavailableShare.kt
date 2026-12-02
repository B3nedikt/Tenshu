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
 * *Remove from this device* for a folder shared with this member that is no longer available
 * (`shared-realm-lifecycle.md` §7.2, SL-7): deletes this device's copy, as a removal does. Member-only, and refused
 * unless [GetShareAvailability] currently reports the folder unavailable.
 *
 * ⚠⚠ The user's choice is the authority, never the relay's unsigned word: nothing removes a copy without this call.
 */
suspend fun SyncService.removeUnavailableShare(realmId: String): TResult<Data?> =
    findOperation<RemoveUnavailableShare>(RemoveUnavailableShare.ID)
        .removeUnavailableShare(realmId)
        .asTaskInteractor<Data?>()
        .execute()

interface RemoveUnavailableShare : Operation {

    fun removeUnavailableShare(realmId: String): RequestObject

    companion object {
        const val ID = "${SyncService.ID}/removeUnavailableShare"

        val Schema = operation(
            id = ID,
            receiver = SyncService.Schema.toType(),
            params = {
                string(Params.REALM_ID)
            },
            returnType = Data.Schema.toType(),
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val REALM_ID = "$ID/realmId"
    }
}
