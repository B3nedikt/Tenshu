package org.tenshu.sync.proxy.impl

import org.tenshu.core.Data
import org.tenshu.core.collection.list.SimpleTList
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.sync.GetShareAvailability
import org.tenshu.sync.ShareAvailability
import org.tenshu.sync.proxy.RealmRegistry

/** [GetShareAvailability]: the member folders [org.tenshu.sync.proxy.ShareAvailabilityTracker] reports ending or gone. */
internal class GetShareAvailabilityImplementation(
    private val realmRegistry: RealmRegistry,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        executionContext: ExecutionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val rows = realmRegistry.shareAvailability?.current().orEmpty().map { (realmId, state) ->
            ShareAvailability.create(
                executionContext.context,
                realmId = realmId,
                erasesAt = state.erasesAt ?: 0L,
                unavailable = state.unavailable,
            )
        }
        return SimpleTList(rows) as T
    }
}
