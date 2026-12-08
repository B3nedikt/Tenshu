package org.tenshu.core.common.transport

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toTList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.parser.BinaryParser
import org.tenshu.core.common.parser.BinarySerializer
import org.tenshu.core.common.request.CallOutcome
import org.tenshu.core.common.transport.RemoteBinaryTaskExecutor.Companion.CALL_OVERDUE_MS
import org.tenshu.core.schema.Type
import org.tenshu.core.toTString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * [CallOutcome.Overdue] — the one report a Control that is **alive and bound but not answering**
 * produces (`core-client-resubscription.md` §4.10): its channel stays up and its calls never end,
 * so without this nothing is ever classified and a reachability engine never re-checks.
 */
class RemoteBinaryTaskExecutorOverdueTest {

    /** Connected, and each call waits for [release] — a frozen Control's binder. */
    private class FrozenTransport(private val response: ByteArray) : TaskTransport {
        var release = CompletableDeferred<Unit>()
        override val isConnected: Boolean get() = true
        override fun bind() {}
        override fun unbind() {}
        override suspend fun call(request: ByteArray): ByteArray {
            release.await()
            return response
        }
        override fun sendFile(uri: String) {}
        override var onCallback: ((ByteArray) -> Unit)? = null
    }

    private val proxy = TestProxy()
    private val parser = BinaryParser(proxy.schemaRegistry, proxy.schemaRegistry)

    private fun task(): TList<Data> =
        listOf<Data>("ping".toTString(proxy.tContext)).toTList(proxy.tContext)

    private fun success(): ByteArray = BinarySerializer().serialize(
        TResult.Success.create<Data?>(context = proxy.tContext, value = null),
        isTopLevel = true,
        expectedType = Type.create(baseSchema = TResult.Schema),
    )

    @Test
    fun aCallStillOutstandingPastTheBoundIsReportedOnceAndStillEnds() = runTest {
        val transport = FrozenTransport(success())
        val outcomes = mutableListOf<CallOutcome>()
        val executor = RemoteBinaryTaskExecutor(BinarySerializer(), parser, transport, proxy.tContext, backgroundScope)
            .apply { setOnCallOutcome { outcomes += it } }

        val call = async { executor.executeAsync(task()) }
        advanceTimeBy(CALL_OVERDUE_MS - 1); runCurrent()
        assertEquals(emptyList(), outcomes, "inside the bound a slow call is just slow")

        advanceTimeBy(2); runCurrent()
        assertEquals(listOf(CallOutcome.Overdue), outcomes)
        advanceTimeBy(CALL_OVERDUE_MS * 10); runCurrent()
        assertEquals(listOf(CallOutcome.Overdue), outcomes, "once per call, not once per bound")

        // The executor reports; it does not give up on the call. A Control that thaws answers it.
        transport.release.complete(Unit)
        assertIs<TResult.Success<*>>(call.await())
        assertEquals(listOf(CallOutcome.Overdue, CallOutcome.Answered), outcomes)
    }

    @Test
    fun aCallAnsweredInsideTheBoundIsNeverOverdue() = runTest {
        val transport = FrozenTransport(success()).apply { release.complete(Unit) }
        val outcomes = mutableListOf<CallOutcome>()
        val executor = RemoteBinaryTaskExecutor(BinarySerializer(), parser, transport, proxy.tContext, backgroundScope)
            .apply { setOnCallOutcome { outcomes += it } }

        executor.executeAsync(task())
        advanceTimeBy(CALL_OVERDUE_MS * 3); runCurrent()
        assertEquals(listOf(CallOutcome.Answered), outcomes, "the watch ended with the call")
    }
}
