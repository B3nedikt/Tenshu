package org.tenshu.identity.proxy.executor

import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.read
import org.tenshu.core.entity.DataId
import org.tenshu.identity.DismissEndedShare
import org.tenshu.identity.EndedShare

/**
 * [DismissEndedShare]: hides a finished [EndedShare]'s notice. A cleanup still running keeps its notice too.
 * ⚠⚠ Never deletes the row: it rejects a grant the owner signed before the revocation.
 */
internal class DismissEndedShareImplementation : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        executionContext: ExecutionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val realmId: TString = params.read(DismissEndedShare.Params.REALM_ID)
        val rowId = DataId.StringDataId.create(executionContext.context, EndedShare.ID, realmId.get())
        val row = executionContext.database.getData(rowId) as? EndedShare
        if (row?.cleanedUp?.get() == true && !row.dismissed.get()) {
            executionContext.saveData(
                EndedShare.create(
                    executionContext.context,
                    realmId = row.realmId.get(),
                    name = row.name.get(),
                    reason = row.reason.get(),
                    endedAt = row.endedAt.toEpochMilliseconds(),
                    endedAuthority = row.endedAuthority.get(),
                    revokedAt = row.revokedAt.toEpochMilliseconds(),
                    learnedFromRecord = row.learnedFromRecord.get(),
                    cleanedUp = true,
                    dismissed = true,
                ),
            )
        }
        return null as T
    }
}
