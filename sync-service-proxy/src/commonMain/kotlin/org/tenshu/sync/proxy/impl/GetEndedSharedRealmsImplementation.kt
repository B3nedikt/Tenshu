package org.tenshu.sync.proxy.impl

import org.tenshu.core.Data
import org.tenshu.core.collection.list.SimpleTList
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.toTString
import org.tenshu.sync.GetEndedSharedRealms
import org.tenshu.sync.proxy.RealmRegistry

/** [GetEndedSharedRealms]: the member realms [org.tenshu.sync.proxy.SharedRealmEnder.isEnded] keeps down. */
internal class GetEndedSharedRealmsImplementation(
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
        val ended = realmRegistry.sharedRealmEnder?.endedMemberRealms().orEmpty()
        return SimpleTList(ended.map { it.toTString(executionContext.context) }) as T
    }
}
