package org.tenshu.identity.proxy.executor

import org.tenshu.core.Data
import org.tenshu.core.collection.list.SimpleTList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.relation.relationReference
import org.tenshu.identity.GetRealmStops
import org.tenshu.identity.IdentityService
import org.tenshu.identity.RealmStop

/** [GetRealmStops]: this account's [RealmStop] rows, without the signature they carry. */
internal class GetRealmStopsImplementation : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        executionContext: ExecutionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val rows = executionContext
            .getArrayData(executionContext.relationReference(IdentityService.Relations.REALM_STOPS))
            ?.toList().orEmpty()
            .filterIsInstance<RealmStop>()
            .map {
                RealmStop.create(
                    executionContext.context,
                    realmId = it.realmId.get(),
                    deletedAt = it.deletedAt.toEpochMilliseconds(),
                    signature = ByteArray(0),
                    erasesAt = it.erasesAt.toEpochMilliseconds(),
                    state = it.state.get(),
                )
            }
        return SimpleTList(rows) as T
    }
}
