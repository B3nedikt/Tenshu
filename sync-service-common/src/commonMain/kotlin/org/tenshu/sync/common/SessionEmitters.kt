package org.tenshu.sync.common

import org.tenshu.core.common.proxy.ExecutionContext

/**
 * The block emitters of the session [this] context belongs to: the ones its own saves go through.
 * Empty where the session registered none (a wiring without sync, or a session that has ended).
 */
fun ExecutionContext.sessionSyncBlockEmitters(): List<SyncBlockEmitter> = observerRegistry.ofType<SyncBlockEmitter>()

/**
 * Waits until every save made through [executionContext]'s session is sealed into an outbound
 * block ([SyncBlockEmitter.awaitEmitIdle]).
 *
 * ⚠⚠ What an operation calls between saving an entity and emitting its bytes. The saves went
 * through the executing session's emitter, so that is the queue to wait for. Falls back to the
 * holder's emitter where the session has none of its own.
 */
suspend fun SyncBlockEmitterHolder?.awaitEmitIdle(executionContext: ExecutionContext) {
    awaitEmitIdleResult(executionContext)
}

/**
 * [awaitEmitIdle], saying whether the session's emit consumer was there to seal
 * ([EmitWaitResult]). Sealed where there is no emitter at all: a wiring without sync has nothing
 * to wait for.
 */
suspend fun SyncBlockEmitterHolder?.awaitEmitIdleResult(executionContext: ExecutionContext): EmitWaitResult {
    val own = executionContext.sessionSyncBlockEmitters().ifEmpty { listOfNotNull(this?.emitter) }
    return EmitWaitResult.of(own.map { it.awaitEmitIdleResult() })
}
