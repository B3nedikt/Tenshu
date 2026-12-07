package org.tenshu.sync.proxy.impl

import org.tenshu.sync.common.sessionSyncBlockEmitters
import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.sync.RenewTaskLease
import org.tenshu.sync.BackgroundTask
import org.tenshu.sync.RegisterTask
import org.tenshu.sync.TransitionTask
import org.tenshu.sync.common.EmitWaitResult
import org.tenshu.sync.common.SyncBlockEmitter
import org.tenshu.sync.proxy.TaskRegistry

/**
 * TaskService op implementations (`core-task-composite.md` §5–§6, TS-3).
 * Register creates the row + **opens the sync lane** (the explicit-open gate
 * `SyncObserver.stageIntoLane` checks); a terminal transition seals the final
 * checkpoint by **closing the lane** and drops the liveness contribution.
 */

private fun TaskRegistry.TaskRow.toComposite(executionContext: ExecutionContext): BackgroundTask =
    BackgroundTask.create(
        context = executionContext.context,
        taskId = taskId,
        specType = specType,
        state = state,
    )

internal class RegisterTaskImplementation(
    private val taskRegistry: TaskRegistry,
    private val laneEmitter: () -> SyncBlockEmitter?,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        executionContext: ExecutionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?
    ): T {
        val taskId = (params?.get(RegisterTask.Params.TASK_ID) as TString).get()
        val spec = params[RegisterTask.Params.SPEC] as Composite
        val specType = spec.schema.id.get()

        // The task's lane lives on this session's part of the sync observer, so the lease sweep
        // closes it there: the row records the session.
        val row = taskRegistry.register(taskId, specType, executionContext.session)
        // Open the task's sync lane so withTask-tagged constituent saves stage
        // (an unopened lane id falls through to the per-save path — the gate).
        laneEmitters(executionContext, laneEmitter).forEach { it.openSyncLane(taskId) }
        return row.toComposite(executionContext) as T
    }
}

internal class RenewTaskLeaseImplementation(
    private val taskRegistry: TaskRegistry,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        executionContext: ExecutionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?
    ): T {
        val taskId = (params?.get(RenewTaskLease.Params.TASK_ID) as TString).get()
        val row = taskRegistry.renewLease(taskId)
            ?: error("RenewTaskLease: unknown task '$taskId' (expired and swept, or never registered)")
        return row.toComposite(executionContext) as T
    }
}

internal class TransitionTaskImplementation(
    private val taskRegistry: TaskRegistry,
    private val laneEmitter: () -> SyncBlockEmitter?,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        executionContext: ExecutionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?
    ): T {
        val taskId = (params?.get(TransitionTask.Params.TASK_ID) as TString).get()
        val transition = (params[TransitionTask.Params.TRANSITION] as TString).get()
        val terminalState = when (transition) {
            TransitionTask.Transitions.COMPLETE -> BackgroundTask.States.DONE
            TransitionTask.Transitions.FAIL -> BackgroundTask.States.FAILED
            TransitionTask.Transitions.CANCEL -> BackgroundTask.States.CANCELLED
            else -> error("TransitionTask: unknown transition '$transition'")
        }
        val row = taskRegistry.transition(taskId, terminalState)
            ?: error("TransitionTask: unknown task '$taskId'")
        // Final checkpoint + lane teardown (D9: task lease = lane lease).
        // ⚠ The row is terminal either way. A lane whose consumer is gone was not sealed: its deltas stay
        // in the durable lane journal, which the next journal replay seals (runtime start or unlock).
        val closed = EmitWaitResult.of(laneEmitters(executionContext, laneEmitter).map { it.closeSyncLaneResult(taskId) })
        if (closed == EmitWaitResult.ConsumerGone) {
            println("TransitionTask -> task '$taskId' is $terminalState, its lane was not sealed (the session's emit consumer is gone); the lane journal keeps its deltas")
        }
        return row.toComposite(executionContext) as T
    }
}

/**
 * Where a task's lane lives: on the part of the sync observer of the session the task's operations
 * execute on, because that session's saves are what stage into it. [fallback] where no emitter is
 * registered.
 */
private fun laneEmitters(executionContext: ExecutionContext, fallback: () -> SyncBlockEmitter?): List<SyncBlockEmitter> =
    executionContext.sessionSyncBlockEmitters().ifEmpty { listOfNotNull(fallback()) }
