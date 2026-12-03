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
 * Undo a *Stop sharing* of [realmId] during its hold (§6.2). Everyone who had access stays out: the owner revokes
 * every earlier member and rotates the key before the folder takes a write, so each person must be invited again.
 * Offline, the request is kept and retried; the folder stays stopped until the relay confirms.
 */
suspend fun SyncService.undoStopSharingRealm(realmId: String): TResult<Data?> =
    findOperation<UndoStopSharingRealm>(UndoStopSharingRealm.ID)
        .undoStopSharingRealm(realmId)
        .asTaskInteractor<Data?>()
        .execute()

interface UndoStopSharingRealm : Operation {

    fun undoStopSharingRealm(realmId: String): RequestObject

    companion object {
        const val ID = "${SyncService.ID}/undoStopSharingRealm"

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
