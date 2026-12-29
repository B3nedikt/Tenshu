package org.tenshu.core.common.proxy

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.InternalError
import org.tenshu.core.Operation
import org.tenshu.core.TResult
import org.tenshu.core.TenshuException
import org.tenshu.core.collection.list.toTList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.impl.InternalErrorDto
import org.tenshu.core.common.impl.OperationDto
import org.tenshu.core.common.module.operation
import org.tenshu.core.common.module.tModule
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.core.TComponent
import org.tenshu.core.core.TContext
import org.tenshu.core.schema.operation
import org.tenshu.core.trait.TerminalOperation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A call in flight when its proxy graph is closed (`LocalTaskExecutor.buildResult`).
 *
 * The incident (`ios-shared-store-sqlite.md` B.25 (443)): on iOS route 1 the shared store's host
 * closes an app's graph and builds a new one when the store finishes migrating. Control's
 * launch-time `getUnlockStatus()` was awaiting its op on the old graph; the op answered, and
 * building the `TResult.Success` around that answer asked the closed graph's Koin for its
 * `DataFactory`. Null, so `NullPointerException` out of `executeAsync`, uncaught in the SKIE
 * wrapper's coroutine: the app aborted on the first launch of every migrating upgrade.
 *
 * [ClosableContext] stands in for `coreCommonModule`'s Koin-backed `TContext`: a live lookup that,
 * once its graph is closed, throws [ProxyGraphClosedException] for everything, as that context does.
 */
class ClosedGraphResultTest {

    private class ClosableContext(private val live: TContext) : TContext {
        var closed = false
        override val components: Map<String, TComponent>
            get() = if (closed) ClosedComponents else live.components
    }

    /**
     * ⚠ What `coreCommonModule`'s context does on a closed graph: a lookup that finds nothing
     * throws [ProxyGraphClosedException] (`ClosedGraphLookupTest`). An empty map here would test a
     * context production no longer has.
     */
    private object ClosedComponents : Map<String, TComponent> by emptyMap() {
        override fun get(key: String): TComponent? = throw ProxyGraphClosedException(null)
    }

    private val opSchema = operation(id = "closed-graph-op", traits = listOf(TerminalOperation.Schema))

    private fun asyncImpl(body: suspend () -> Unit) = object : AsyncOperationImplementation {
        @Suppress("UNCHECKED_CAST")
        override suspend fun <T : Data?> execute(
            sessionContext: SessionContext,
            operationContext: OperationContext?,
            implementationFactory: OperationImplementationFactory,
            caller: Any?,
            params: Map<String, Data>?
        ): T {
            body()
            return null as T
        }
    }

    private fun testProxy(impl: AsyncOperationImplementation): TestProxy =
        TestProxy(
            implementationFactoryOverride = { id, _ -> if (id == "closed-graph-op") impl else null }
        ).apply {
            schemaRegistry.registerConfig(
                tModule { operation(interfaceClass = Operation::class, protocolSchema = opSchema) }
            )
        }

    /** The proxy's session, rebuilt over a context that can be closed — every other part shared. */
    private fun TestProxy.sessionOver(context: ClosableContext): SessionContext {
        val session = sessionContext
        return SessionContext(
            context = context,
            database = session.database,
            traitResolver = session.traitResolver,
            implementationFactory = session.implementationFactory,
            clientConnection = session.clientConnection,
            pureOperationRunner = session.pureOperationRunner,
            materializer = session.materializer,
            sessionScope = session.sessionScope,
        )
    }

    private fun TestProxy.task() =
        listOf<Data>(OperationDto(params = emptyMap(), schema = opSchema)).toTList(tContext)

    @Test
    fun anInFlightCallWhoseGraphClosesBeforeItAnswers_stillGetsItsAnswer_notANullPointer() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val proxy = testProxy(asyncImpl { started.complete(Unit); release.await() })
        val context = ClosableContext(proxy.tContext)
        val session = proxy.sessionOver(context)
        // A session that has served before (the launch's schema announce, on the device):
        // its component snapshot was taken while the graph was open.
        session.components

        var result: TResult<Data>? = null
        var thrown: Throwable? = null
        val caller = launch {
            try {
                result = LocalTaskExecutor(session).executeAsync(proxy.task())
            } catch (t: Throwable) {
                thrown = t
            }
        }
        started.await()
        // The host's rebuild: the old graph's Koin is closed while the op is still running.
        context.closed = true
        release.complete(Unit)
        caller.join()

        assertEquals(null, thrown, "the closed graph must not throw out of the call: $thrown")
        assertIs<TResult.Success<*>>(result, "the op's answer reaches its caller")
    }

    @Test
    fun aTypedFailureOnAClosedGraph_isStillReturnedAsAFailure() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val proxy = testProxy(
            asyncImpl {
                started.complete(Unit)
                release.await()
                throw TenshuException(InternalErrorDto(internalDetail = "made-up failure"))
            }
        )
        val context = ClosableContext(proxy.tContext)
        val session = proxy.sessionOver(context)
        session.components

        var result: TResult<Data>? = null
        val caller = launch { result = LocalTaskExecutor(session).executeAsync(proxy.task()) }
        started.await()
        context.closed = true
        release.complete(Unit)
        caller.join()

        val failure = assertIs<TResult.Failure<*>>(result)
        assertEquals("made-up failure", assertIs<InternalError>(failure.error).internalDetail?.get())
    }

    @Test
    fun aClosedGraphWithNothingLeftToBuildAResult_endsTheCallAsACancellation() = runTest {
        val proxy = testProxy(asyncImpl {})
        val context = ClosableContext(proxy.tContext)
        // A session that never resolved its components while the graph was open.
        val session = proxy.sessionOver(context)
        context.closed = true

        var thrown: Throwable? = null
        val caller = launch {
            try {
                LocalTaskExecutor(session).executeAsync(proxy.task())
            } catch (t: Throwable) {
                thrown = t
            }
        }
        caller.join()

        // Anything but a NullPointerException: an uncaught one is the abort. A cancellation is
        // what a coroutine (or a Swift caller through SKIE) can end on without crashing.
        assertTrue(thrown is CancellationException, "expected a cancellation, got: $thrown")
        assertIs<ProxyGraphClosedException>(thrown)
    }
}
