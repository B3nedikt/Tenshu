package org.tenshu.place.proxy.executor

import org.tenshu.core.Data
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.SyncOperationImplementation
import org.tenshu.core.common.proxy.executor.read
import org.tenshu.core.place.PlaceMerge
import org.tenshu.core.place.RecordPlaceMerge

internal class RecordPlaceMergeImplementation : SyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?
    ): T {
        val merge: PlaceMerge = params.read(RecordPlaceMerge.Params.MERGE)

        // `SessionContext.saveData` — fires the SyncObserver (outbound SyncBlock) and the generic
        // RelationMaintainer. Never `Database.saveData`, which bypasses both.
        sessionContext.saveData(merge)

        return null as T
    }
}
