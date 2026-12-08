package org.tenshu.sync

import org.tenshu.core.Operation
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.asTaskInteractor
import org.tenshu.core.collection.list.TList
import org.tenshu.core.core.findOperation
import org.tenshu.core.request.RequestObject
import org.tenshu.core.schema.listType
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.toType
import org.tenshu.core.trait.IoOperation
import org.tenshu.core.trait.TerminalOperation

/**
 * The ids of the folders shared **with** this member whose access ended on this device (removed, stopped, left, or
 * removed as unavailable) and that no newer invitation replaced (`shared-realm-lifecycle.md` §5.3, share lifecycle's
 * final review, finding 7).
 *
 * ⚠⚠ A synced membership row can come back for such a folder without its member key (another of the member's devices
 * re-saved it), and an app listing memberships would show a folder this device can no longer open. Apps leave these
 * out of *Shared with me*.
 *
 * ⚠ A Control without this op answers `UnsupportedOperationError`; an app then lists every membership, as it did.
 */
suspend fun SyncService.getEndedSharedRealms(): TResult<TList<TString>> =
    findOperation<GetEndedSharedRealms>(GetEndedSharedRealms.ID)
        .getEndedSharedRealms()
        .asTaskInteractor<TList<TString>>()
        .execute()

interface GetEndedSharedRealms : Operation {

    fun getEndedSharedRealms(): RequestObject

    companion object {
        const val ID = "${SyncService.ID}/getEndedSharedRealms"

        val Schema = operation(
            id = ID,
            receiver = SyncService.Schema.toType(),
            params = {},
            returnType = listType(),
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }
}
