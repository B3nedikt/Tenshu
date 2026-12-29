package org.tenshu.core.common.transport

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.tenshu.core.Data
import org.tenshu.core.Operation
import org.tenshu.core.TResult
import org.tenshu.core.TaskInteractor
import org.tenshu.core.WithTaskElement
import org.tenshu.core.common.DefaultInteractorProvider
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.impl.OperationDto
import org.tenshu.core.common.impl.OperationRo
import org.tenshu.core.common.module.operation
import org.tenshu.core.common.module.tModule
import org.tenshu.core.common.parser.BinaryParser
import org.tenshu.core.common.parser.BinarySerializer
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.request.LocalRequestChain
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.operation
import org.tenshu.core.trait.IoOperation
import org.tenshu.core.trait.TerminalOperation
import org.tenshu.core.userInitiatedWork
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A plain `IoOperation` called inside a `withTask` block stops in the proxy when its caller is
 * cancelled (`docs/proposals/file-remove-bg-upload-variants.md` R1) — what lets a bulk loop call
 * the plain op and still have stop reach the file in flight.
 *
 * ⚠⚠ The second half is the negative: **outside** a task a plain call is not stopped by its
 * caller, and a write started from a closing screen relies on that.
 */
class TaskCallStopsWithCallerTest {

    private val ioSchema = operation(
        id = "task-call-io-stub",
        traits = listOf(TerminalOperation.Schema, IoOperation.Schema),
    )

    /** Holds its request open until [release]; says whether it ended or was stopped. */
    private class HoldOp : AsyncOperationImplementation {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()

        override suspend fun <T : Data?> execute(
            sessionContext: SessionContext,
            operationContext: OperationContext?,
            implementationFactory: OperationImplementationFactory,
            caller: Any?,
            params: Map<String, Data>?,
        ): T {
            started.complete(Unit)
            try {
                release.await()
            } catch (e: CancellationException) {
                stopped.complete(Unit)
                throw e
            }
            finished.complete(Unit)
            @Suppress("UNCHECKED_CAST")
            return null as T
        }
    }

    /**
     * Binder-shaped, the harder of the two wires: a call in flight does not answer its caller's
     * cancellation (one blocking transaction), and only [cancel] reaches the proxy.
     */
    private class BlockingTransport(private val proxy: TestProxy) : TaskTransport {
        val methods: MutableList<String> = CopyOnWriteArrayList()
        val cancels: MutableList<String> = CopyOnWriteArrayList()
        private val scope = CoroutineScope(Dispatchers.Default)

        override val isConnected: Boolean = true
        override fun bind() {}
        override fun unbind() {}
        override suspend fun call(request: ByteArray): ByteArray =
            withContext(NonCancellable) { proxy.gateway.call(CLIENT, request) }.also { methods += "call" }

        override suspend fun callCancellable(request: ByteArray, taskId: String): ByteArray {
            methods += "callCancellable"
            return held { proxy.gateway.call(CLIENT, request, taskId = taskId) }
        }

        override suspend fun callCancellableUserInitiated(request: ByteArray, taskId: String): ByteArray {
            methods += "callCancellableUserInitiated"
            return held { proxy.gateway.call(CLIENT, request, taskId = taskId, userInitiated = true) }
        }

        /** A stopped task is answered with nothing, as Control's service answers one. */
        private suspend fun held(call: suspend () -> ByteArray): ByteArray =
            withContext(NonCancellable) {
                try {
                    call()
                } catch (_: CancellationException) {
                    ByteArray(0)
                }
            }

        override fun cancel(taskId: String) {
            cancels += taskId
            scope.launch { proxy.gateway.cancel(CLIENT, taskId) }
        }

        override fun sendFile(uri: String) {}
        override var onCallback: ((ByteArray) -> Unit)? = null
    }

    private class Rig(val op: HoldOp, stub: OperationSchema) {
        val proxy = TestProxy(
            coroutineScope = CoroutineScope(Dispatchers.Default),
            implementationFactoryOverride = { id, _ -> if (id == stub.id.get()) op else null },
        ).apply {
            schemaRegistry.registerConfig(
                tModule { operation(interfaceClass = Operation::class, protocolSchema = stub) },
            )
            admitSchemaSession(CLIENT)
        }
        val transport = BlockingTransport(proxy)
        val executor = RemoteBinaryTaskExecutor(
            BinarySerializer(),
            BinaryParser(proxy.schemaRegistry, proxy.schemaRegistry),
            transport,
            proxy.tContext,
        )
        val provider = DefaultInteractorProvider(taskExecutorProvider = { executor })

        private fun ro(schema: OperationSchema) = object : OperationRo(
            requestChain = LocalRequestChain(executor, proxy.tContext)
                .addArray(OperationDto(schema = schema, params = emptyMap())),
            context = proxy.tContext,
        ) {
            override val schema = schema
        }

        /** The call as an app makes it: resolve the interactor, then suspend in it. */
        suspend fun callPlain(schema: OperationSchema): TResult<Data?> {
            @Suppress("UNCHECKED_CAST")
            val interactor = provider.getInteractor<Data?>(ro(schema)) as TaskInteractor<Data?>
            return interactor.execute()
        }
    }

    /**
     * Detached from the test's own scope: a caller that cannot unwind must fail its test's wait,
     * not hold `runBlocking` open for ever.
     */
    private fun caller(block: suspend () -> Unit): Job = CoroutineScope(Dispatchers.Default).launch {
        try {
            block()
        } catch (_: CancellationException) {
        }
    }

    @Test
    fun insideATask_aPlainCallIsStoppedInTheProxyWhenItsCallerIsCancelled() = runBlocking {
        val rig = Rig(HoldOp(), ioSchema)

        val caller = caller { withContext(WithTaskElement("task-1")) { rig.callPlain(ioSchema) } }
        withTimeout(5_000) { rig.op.started.await() }
        assertEquals(1, rig.proxy.gateway.inFlightCount.value, "a task's call is registered in flight")

        caller.cancel()

        try {
            // The proxy's coroutine stops, and the caller unwinds without waiting for the transaction.
            withTimeout(5_000) { rig.op.stopped.await() }
            withTimeout(5_000) { caller.join() }
            assertEquals(listOf("task-1"), rig.transport.cancels)
            assertFalse(rig.op.finished.isCompleted, "the op was stopped, not run to its end")
        } finally {
            rig.op.release.complete(Unit)
        }
    }

    @Test
    fun outsideATask_aPlainCallIsNotStoppedByItsCaller() = runBlocking {
        val rig = Rig(HoldOp(), ioSchema)

        val caller = caller { rig.callPlain(ioSchema) }
        withTimeout(5_000) { rig.op.started.await() }

        caller.cancel()
        rig.op.release.complete(Unit)

        withTimeout(5_000) { rig.op.finished.await() }
        withTimeout(5_000) { caller.join() }
        assertFalse(rig.op.stopped.isCompleted, "a plain call outside a task runs to its end")
        assertTrue(rig.transport.cancels.isEmpty(), "and no cancel is sent for it")
    }

    @Test
    fun insideATask_aCallThatRunsToItsEndReturnsItsResultAndSendsNoCancel() = runBlocking {
        val rig = Rig(HoldOp(), ioSchema)
        rig.op.release.complete(Unit)

        val result = withTimeout(5_000) {
            withContext(WithTaskElement("task-2")) { rig.callPlain(ioSchema) }
        }

        assertTrue(result is TResult.Success, "got $result")
        assertTrue(rig.transport.cancels.isEmpty(), "a parked cancel would stop the task's next call")
        assertEquals(listOf("callCancellable"), rig.transport.methods)
    }

    @Test
    fun insideATask_theUserStartedMarkStillReachesTheProxy() = runBlocking {
        val rig = Rig(HoldOp(), ioSchema)

        val caller = caller {
            userInitiatedWork { withContext(WithTaskElement("task-3")) { rig.callPlain(ioSchema) } }
        }
        withTimeout(5_000) { rig.op.started.await() }

        assertEquals(listOf("callCancellableUserInitiated"), rig.transport.methods)
        assertEquals(1, rig.proxy.gateway.userInitiatedInFlightCount.value)

        rig.op.release.complete(Unit)
        withTimeout(5_000) { caller.join() }
    }

    private companion object {
        const val CLIENT = "c1"
    }
}
