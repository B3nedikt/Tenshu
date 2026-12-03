package org.tenshu.sync.proxy.impl

import kotlinx.coroutines.sync.withLock
import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.sync.RemoveUnavailableShare
import org.tenshu.sync.proxy.RealmRegistry
import org.tenshu.sync.proxy.SharedRealmGrantException

/**
 * [RemoveUnavailableShare]: the member chose *Remove from this device* for a folder the relay says is gone
 * (`shared-realm-lifecycle.md` §7.2). Wraps [org.tenshu.sync.proxy.SharedRealmEnder.endUnavailable], which refuses a
 * folder that is not reported unavailable, and an owned one.
 */
internal class RemoveUnavailableShareImplementation(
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
        val realmId = (params?.get(RemoveUnavailableShare.Params.REALM_ID) as? TString)?.get()
            ?: error("RemoveUnavailableShare requires realmId")
        val ender = realmRegistry.sharedRealmEnder
            ?: throw SharedRealmGrantException("this device cannot remove shared folders")
        val removed = realmRegistry.grantOps.withLock { ender.endUnavailable(realmId) }
        if (!removed) throw SharedRealmGrantException("this folder is still available, or not one shared with you")
        return null as T
    }
}
