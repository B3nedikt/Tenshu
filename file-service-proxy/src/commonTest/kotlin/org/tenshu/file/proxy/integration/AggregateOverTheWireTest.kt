package org.tenshu.file.proxy.integration

import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.Maybe
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.maxOf
import org.tenshu.core.collection.list.minOf
import org.tenshu.core.collection.list.sumOf
import org.tenshu.core.common.DefaultInteractorProvider
import org.tenshu.core.common.FakeClock
import org.tenshu.core.common.TenshuEnvironment
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createTestContext
import org.tenshu.core.common.proxy.LocalTaskExecutor
import org.tenshu.core.common.request.AsyncTaskExecutor
import org.tenshu.core.common.request.LocalRequestChain
import org.tenshu.core.common.request.TaskRequestChain
import org.tenshu.core.file.File
import org.tenshu.core.file.FileService
import org.tenshu.core.file.LastModifiedAt
import org.tenshu.core.file.Size
import org.tenshu.core.file.files
import org.tenshu.core.file.name
import org.tenshu.core.file.system.uploadFile
import org.tenshu.core.number.TInteger
import org.tenshu.core.resolve
import org.tenshu.core.schema.Type
import org.tenshu.core.time.UnixInstant
import org.tenshu.file.test.createFileProxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The aggregates (`core-chain-aggregates.md` A1) over the **wire**: the client builds the chain
 * with the DSL, it is serialised to bytes, the proxy's gateway runs it, and the reply is parsed
 * back. In-process tests hand live objects across and would not notice a `Maybe` of a value that
 * cannot be decoded, nor a reply that carried the rows.
 */
class AggregateOverTheWireTest {

    /** Serialises each task into [proxy]'s gateway, and keeps every reply's size. */
    private class WireExecutor(private val proxy: TestProxy) : AsyncTaskExecutor {
        val replySizes = mutableListOf<Int>()

        override fun execute(task: TList<Data>): TResult<Data> = error("the wire is asynchronous")

        override suspend fun executeAsync(task: TList<Data>): TResult<Data> {
            // Framed as `RemoteBinaryTaskExecutor` frames a request: a top-level list.
            val request = proxy.serializer.serialize(task, isTopLevel = true, expectedType = Type.create(baseSchema = TList.Schema))
            val reply = proxy.handleRequest(request)
            replySizes += reply.size
            return proxy.parser.parse(reply)
        }
    }

    private class Seeded(val proxy: TestProxy, val wire: WireExecutor, val client: FileService, val lastUpload: Long)

    /**
     * Three files, uploaded in an order that matches neither their size order nor its reverse,
     * through the proxy in-process; then a client that reaches the same proxy only over bytes.
     */
    private suspend fun seeded(): Seeded {
        val clock = FakeClock(initial = 1_000L)
        val proxy = createFileProxy(clock = clock)
        val local = LocalTaskExecutor(proxy.executionContext)
        val seeding: FileService = TenshuEnvironment(
            taskExecutor = local,
            schemaRegistry = proxy.schemaRegistry,
            requestChainFactory = { context -> LocalRequestChain(local, context) },
            tContext = proxy.tContext,
        ).getService(FileService.ID)
        listOf("b.txt" to 30, "a.txt" to 10, "c.txt" to 20).forEach { (name, size) ->
            clock.advance(10)
            check(seeding.defaultFileSystem.uploadFile("/", name, ByteArray(size)) is TResult.Success) { name }
        }

        val wire = WireExecutor(proxy)
        val clientContext = createTestContext(
            schemaRegistry = proxy.schemaRegistry,
            interactorProvider = DefaultInteractorProvider { wire },
        )
        val client: FileService = TenshuEnvironment(
            taskExecutor = wire,
            schemaRegistry = proxy.schemaRegistry,
            requestChainFactory = { context -> TaskRequestChain(wire, context) },
            tContext = clientContext,
        ).getService(FileService.ID)
        return Seeded(proxy, wire, client, lastUpload = clock.nowEpochMillis())
    }

    @Test
    fun aSumComesBackAsOneInteger_notTheRows() = runTest {
        val seeded = seeded()

        val total = seeded.client.defaultFileSystem.root.files.sumOf(File.Size).resolve()

        assertEquals(60L, assertIs<TInteger>(success(total)).get())
        // ⚠ The reply is a success wrapping one integer: a few dozen bytes, where three rows with
        // their paths would be hundreds.
        assertTrue(seeded.wire.replySizes.single() < 64, "reply of ${seeded.wire.replySizes.single()} bytes")
    }

    @Test
    fun maxOfAPropertyArrivesAsAMaybeOfItsValue() = runTest {
        val seeded = seeded()
        val files = seeded.client.defaultFileSystem.root.files

        val newest = success(files.maxOf(File.LastModifiedAt).resolve())
        val smallest = success(files.minOf(File.Size).resolve())

        // ⚠ `UnixInstant`, not just `TInteger`: an instant is a `TInteger` subtype, so the wider
        // assertion would pass with the property's type lost on the way.
        assertEquals(seeded.lastUpload, assertIs<UnixInstant>(newest).get())
        assertEquals(10L, assertIs<TInteger>(smallest).get())
    }

    @Test
    fun maxOfASelectorArrivesTypedAsTheKey() = runTest {
        val seeded = seeded()

        val last = success(seeded.client.defaultFileSystem.root.files.maxOf { name }.resolve())

        assertEquals("c.txt", assertIs<TString>(last).get())
    }

    @Test
    fun anEmptyFolderHasNoMaximum_andSumsToZero() = runTest {
        val proxy = createFileProxy(clock = FakeClock(initial = 1_000L))
        val wire = WireExecutor(proxy)
        val client: FileService = TenshuEnvironment(
            taskExecutor = wire,
            schemaRegistry = proxy.schemaRegistry,
            requestChainFactory = { context -> TaskRequestChain(wire, context) },
            tContext = createTestContext(schemaRegistry = proxy.schemaRegistry, interactorProvider = DefaultInteractorProvider { wire }),
        ).getService(FileService.ID)
        val files = client.defaultFileSystem.root.files

        assertEquals(null, success(files.maxOf(File.Size).resolve()))
        assertEquals(0L, assertIs<TInteger>(success(files.sumOf(File.Size).resolve())).get())
    }
}

/** The success's value, or a failure that names the proxy's error rather than its class. */
private fun success(result: TResult<*>): Data? = when (result) {
    is TResult.Success<*> -> result.value
    is TResult.Failure<*> -> throw AssertionError("expected a success, got ${result.error.schema.id.get()}: ${result.error}")
    else -> throw AssertionError("unexpected result $result")
}
