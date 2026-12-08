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
 * *Stop sharing* the realm [realmId] this account owns (`shared-realm-lifecycle.md` §6.2): one master-signed relay
 * operation that ends every member's access at once. The relay erases the realm after a 7-day hold, during which
 * [undoStopSharingRealm] restores it. The owner's personal files are never touched. Owner-only.
 */
suspend fun SyncService.stopSharingRealm(realmId: String): TResult<Data?> =
    findOperation<StopSharingRealm>(StopSharingRealm.ID)
        .stopSharingRealm(realmId)
        .asTaskInteractor<Data?>()
        .execute()

interface StopSharingRealm : Operation {

    fun stopSharingRealm(realmId: String): RequestObject

    companion object {
        const val ID = "${SyncService.ID}/stopSharingRealm"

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
