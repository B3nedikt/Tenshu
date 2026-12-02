package org.tenshu.identity.proxy.executor

import org.tenshu.core.Data
import org.tenshu.core.collection.list.SimpleTList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.relation.relationReference
import org.tenshu.identity.EndedShare
import org.tenshu.identity.GetEndedShares
import org.tenshu.identity.IdentityService

/** [GetEndedShares]: this device's [EndedShare] rows, without the member key they name. */
internal class GetEndedSharesImplementation : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        executionContext: ExecutionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val rows = executionContext
            .getArrayData(executionContext.relationReference(IdentityService.Relations.ENDED_SHARES))
            ?.toList().orEmpty()
            .filterIsInstance<EndedShare>()
            .filterNot { it.dismissed.get() }
            .map {
                EndedShare.create(
                    executionContext.context,
                    realmId = it.realmId.get(),
                    name = it.name.get(),
                    reason = it.reason.get(),
                    endedAt = it.endedAt.toEpochMilliseconds(),
                    endedAuthority = ByteArray(0),
                    revokedAt = it.revokedAt.toEpochMilliseconds(),
                    learnedFromRecord = it.learnedFromRecord.get(),
                    cleanedUp = it.cleanedUp.get(),
                )
            }
        return SimpleTList(rows) as T
    }
}
