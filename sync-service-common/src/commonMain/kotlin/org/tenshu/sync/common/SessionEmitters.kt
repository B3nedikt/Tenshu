package org.tenshu.sync.common

import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.Session

/**
 * A [SyncBlockEmitter] that keeps a part per session: the one sync observer of an engine, registered
 * once on the proxy's store-wide registry (`core-session-proxy-context.md` SC-D4). A session's saves,
 * waits and task lanes are its own part's; see [emitterFor].
 */
interface PerSessionSyncBlockEmitter : SyncBlockEmitter {
    /**
     * The emitter [session]'s operations wait on and open their task lanes on: its own part, answering
     * or not (so a wait on a session that has ended reports [EmitWaitResult.ConsumerGone]), or the
     * engine's own part for a session with none and for `null` (a write no app made).
     */
    fun emitterFor(session: Session?): SyncBlockEmitter
}

/**
 * The block emitters of the session [this] context belongs to: the ones its own saves go through.
 * Looked up on the proxy's store-wide registry, each
 * [PerSessionSyncBlockEmitter] answering with this session's part ([ExecutionContext.session], the
 * same for every per-request context of the session). Empty where no emitter is registered (a wiring
 * without sync).
 */
fun ExecutionContext.sessionSyncBlockEmitters(): List<SyncBlockEmitter> =
    proxy.observerRegistry.ofType<SyncBlockEmitter>()
        .map { if (it is PerSessionSyncBlockEmitter) it.emitterFor(session) else it }

/**
 * Waits until every save made through [executionContext]'s session is sealed into an outbound
 * block ([SyncBlockEmitter.awaitEmitIdle]).
 *
 * ⚠⚠ What an operation calls between saving an entity and emitting its bytes. The saves went
 * through the executing session's part, so that is the queue to wait for. Falls back to the
 * holder's emitter where no emitter is registered.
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
