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
 * Leave the shared folder [realmId] as a member (`shared-realm-lifecycle.md` §6.1): sign a leave notice with this
 * member's authority key and queue it, sealed, for the owner, then remove the folder's copy from this device. The
 * owner's next poll removes the member and rotates the key. Member-only.
 *
 * ⚠ A Control without this op answers `UnsupportedOperationError`; an app routes that to "update Control".
 */
suspend fun SyncService.leaveSharedRealm(realmId: String): TResult<Data?> =
    findOperation<LeaveSharedRealm>(LeaveSharedRealm.ID)
        .leaveSharedRealm(realmId)
        .asTaskInteractor<Data?>()
        .execute()

interface LeaveSharedRealm : Operation {

    fun leaveSharedRealm(realmId: String): RequestObject

    companion object {
        const val ID = "${SyncService.ID}/leaveSharedRealm"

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
