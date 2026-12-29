package org.tenshu.routine.proxy.impl

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.tenshu.core.Data
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.routine.proxy.FiringResult
import org.tenshu.routine.proxy.RoutineEngineFactory
import org.tenshu.sync.ScheduledRunDeferred

/**
 * The engine's scheduled wake (`routines-engine.md` §4.9). Parameter-less by
 * design — it finds its own work.
 *
 * ⚠⚠ Carries `HeadlessSafe` on its schema; `ScheduleImplementation` is
 * fail-closed and would refuse to arm it otherwise.
 *
 * ⚠⚠ The OS wakes a closed app, which has heard from nobody yet, and may end it again as soon as this returns. So it syncs
 * here when a firing needs that, and asks the OS for another wake when it still does: `RoutineClock` is not there to.
 */
internal class EvaluateDueRoutinesImplementation(
    private val nowEpochMs: () -> Long,
    private val thisDeviceId: () -> String?,
    private val lastSyncedAtEpochMs: () -> Long?,
    private val syncNow: suspend () -> Unit,
    private val hostsDeviceBridge: Boolean,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?
    ): T {
        val engine = RoutineEngineFactory.create(
            sessionContext = sessionContext,
            implementationFactory = implementationFactory,
            nowEpochMs = nowEpochMs,
            thisDeviceId = thisDeviceId,
            // RE-3: the real roster, read from the SessionContext the
            // dispatcher hands us — the only place it is actually available.
            roster = RoutineEngineFactory.realmRoster(sessionContext, thisDeviceId),
            lastSyncedAtEpochMs = lastSyncedAtEpochMs,
            hostsDeviceBridge = hostsDeviceBridge,
        )
        fun waits() = engine.evaluateDue().any { it is FiringResult.AwaitingSync }
        if (waits()) {
            runCatching { withTimeoutOrNull(SYNC_MS) { syncNow() } }.onFailure { currentCoroutineContext().ensureActive() }
            if (waits()) throw ScheduledRunDeferred(RETRY_MS, "a routine waits to hear from the other devices")
        }
        return null as T
    }

    private companion object {
        const val SYNC_MS = 20_000L
        const val RETRY_MS = 30_000L
    }
}
