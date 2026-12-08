package org.tenshu.sync

import org.tenshu.core.Operation
import org.tenshu.core.TResult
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
 * The folders shared with this member that are ending or gone because their owner closed their account
 * (`shared-realm-lifecycle.md` §7.2, SL-7). A folder not listed is as it was.
 *
 * ⚠ A Control without this op answers `UnsupportedOperationError`; an app then shows no end date, which is what it
 * showed before.
 */
suspend fun SyncService.getShareAvailability(): TResult<TList<ShareAvailability>> =
    findOperation<GetShareAvailability>(GetShareAvailability.ID)
        .getShareAvailability()
        .asTaskInteractor<TList<ShareAvailability>>()
        .execute()

interface GetShareAvailability : Operation {

    fun getShareAvailability(): RequestObject

    companion object {
        const val ID = "${SyncService.ID}/getShareAvailability"

        val Schema = operation(
            id = ID,
            receiver = SyncService.Schema.toType(),
            params = {},
            returnType = listType(),
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }
}
