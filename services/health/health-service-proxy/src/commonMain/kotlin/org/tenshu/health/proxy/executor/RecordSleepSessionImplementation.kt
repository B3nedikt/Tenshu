package org.tenshu.health.proxy.executor

import org.tenshu.core.Data
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.SyncOperationImplementation
import org.tenshu.core.common.proxy.executor.read
import org.tenshu.core.health.RecordSleepSession
import org.tenshu.core.health.SleepSession

internal class RecordSleepSessionImplementation : SyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?
    ): T {
        val sleepSession: SleepSession = params.read(RecordSleepSession.Params.SLEEP_SESSION)

        // Persist via `SessionContext.saveData` — fires `SyncObserver` (outbound SyncBlock)
        // and `SleepSessionRelationMaintainer` (adds to `HealthService.Relations.SLEEP_SESSIONS`).
        // Never `Database.saveData` / `addDataToArray`, which bypass `SyncObserver`.
        sessionContext.saveData(sleepSession)

        return null as T
    }
}
