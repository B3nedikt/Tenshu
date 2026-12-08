package org.tenshu.sync.proxy.impl

import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.SyncOperationImplementation
import org.tenshu.core.toTBoolean
import org.tenshu.sync.SetUpLocalUnlock
import org.tenshu.sync.common.SyncManager

internal class SetUpLocalUnlockImplementation(
    private val syncManager: SyncManager,
) : SyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?
    ): T {
        val passphrase =
            (params?.get(SetUpLocalUnlock.Params.PASSPHRASE) as TString).get()
        val ok = syncManager.setUpLocalUnlock(passphrase)
        return ok.toTBoolean(sessionContext.context) as T
    }
}
