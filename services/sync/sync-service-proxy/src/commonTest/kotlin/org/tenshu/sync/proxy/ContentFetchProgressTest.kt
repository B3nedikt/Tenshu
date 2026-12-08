package org.tenshu.sync.proxy

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.tenshu.core.TResult
import org.tenshu.core.UnsupportedOperationError
import org.tenshu.core.id
import org.tenshu.core.Data
import org.tenshu.core.common.module.ModuleConfiguration
import org.tenshu.core.common.parser.BinaryParser
import org.tenshu.core.common.parser.BinarySerializer
import org.tenshu.core.common.request.AsyncTaskExecutor
import org.tenshu.core.schema.Type
import org.tenshu.sync.ContentFetchProgressValue
import org.tenshu.core.collection.list.TList
import org.tenshu.core.common.SyntheticTestData
import org.tenshu.core.common.TenshuEnvironment
import org.tenshu.core.common.DefaultInteractorProvider
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createTestContext
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.proxy.ContentFetchProgressSnapshot
import org.tenshu.core.common.proxy.ContentFetchProgressSnapshot.Companion.UNKNOWN_TOTAL
import org.tenshu.core.common.proxy.LocalTaskExecutor
import org.tenshu.core.common.proxy.OnDemandResolution
import org.tenshu.core.common.request.LocalRequestChain
import org.tenshu.core.entity.DataId
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.sync.ContentFetchProgress
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.SyncService
import org.tenshu.sync.client.syncServiceClientModule
import org.tenshu.sync.common.SyncRelay
import org.tenshu.sync.common.syncServiceCommonModule
import org.tenshu.sync.contentFetchProgress
import org.tenshu.sync.proxy.impl.ContentFetchProgressImplementation
import org.tenshu.sync.proxy.impl.OnDemandResolutionImpl
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * How far a whole-file fetch has got (`drive-content-preview.md` §2.2): the holder, the resolve that feeds it, and the
 * `contentFetchProgress` stream op that reads it over the wire. The per-chunk reports themselves are pinned in
 * `FileContentReadPathTest`, which has the manifest fixture.
 */
class ContentFetchProgressTest {

    private val key = ContentFetchProgressHolder.Key(SyntheticTestData.ID, "/a.jpg", DATA)

    // ---- holder ----

    @Test
    fun aFetchStartsWithNoSize_thenReportsItsTotalAndBytes_andIsGoneWhenItFinishes() {
        val holder = ContentFetchProgressHolder()
        assertNull(holder.current(key))

        val fetch = holder.start(key)
        assertEquals(ContentFetchProgressSnapshot(0L, UNKNOWN_TOTAL), holder.current(key))
        fetch.total(5_000L)
        fetch.written(2_000L)
        assertEquals(ContentFetchProgressSnapshot(2_000L, 5_000L), holder.current(key))

        holder.finish(fetch)
        assertNull(holder.current(key))
        assertTrue(holder.progress.value.isEmpty(), "a finished key leaves no entry behind")
    }

    @Test
    fun oneOfTwoFetchesOfAFileFinishing_leavesTheOtherShowing() {
        val holder = ContentFetchProgressHolder()
        val viewer = holder.start(key)
        val keepOffline = holder.start(key)
        viewer.total(5_000L)
        viewer.written(4_000L)
        keepOffline.total(5_000L)
        keepOffline.written(1_000L)
        assertEquals(4_000L, holder.current(key)?.writtenBytes, "the one furthest along shows")

        holder.finish(viewer)
        assertEquals(ContentFetchProgressSnapshot(1_000L, 5_000L), holder.current(key))

        holder.finish(keepOffline)
        assertNull(holder.current(key))
    }

    @Test
    fun aReportAfterItsFetchFinished_doesNotBringTheKeyBack() {
        val holder = ContentFetchProgressHolder()
        val fetch = holder.start(key)
        holder.finish(fetch)

        fetch.written(1_000L)
        fetch.total(5_000L)

        assertNull(holder.current(key))
    }

    @Test
    fun aThumbnailFetchOfTheSameFile_neverShowsUnderItsContent() {
        val holder = ContentFetchProgressHolder()
        val thumbnail = holder.start(key.copy(propertyId = THUMBNAIL))
        thumbnail.total(9_000L)

        assertNull(holder.current(key))
    }

    // ---- resolve: every exit finishes its fetch ----

    @Test
    fun resolveRecordsItsFetchWhileItRuns_andFinishesItOnSuccess() = runTest {
        val proxy = TestProxy(schemaRegistry = createSyntheticTestRegistry())
        val seenDuring = MutableStateFlow<ContentFetchProgressSnapshot?>(null)
        lateinit var resolver: OnDemandResolutionImpl
        val relay = object : SyncRelay by MockSyncRelay(proxy.tContext) {
            override suspend fun fetchEntityBlocks(entityWireId: String): TResult<TList<SyncBlock>> {
                seenDuring.value = resolver.fetchProgress.current(key)
                return TResult.Success.create(proxy.tContext, value = null)
            }
        }
        resolver = OnDemandResolutionImpl(relay, holderWithProcessor(proxy))

        val result = resolver.resolve(proxy.sessionContext, entity(proxy), DATA, null)

        assertTrue(result is TResult.Success)
        assertEquals(ContentFetchProgressSnapshot(0L, UNKNOWN_TOTAL), seenDuring.value, "recorded while fetching")
        assertNull(resolver.fetchProgress.current(key), "finished once resolve returned")
    }

    @Test
    fun resolveWithNoProcessorYet_finishesItsFetch() = runTest {
        val proxy = TestProxy(schemaRegistry = createSyntheticTestRegistry())
        val resolver = OnDemandResolutionImpl(MockSyncRelay(proxy.tContext), SyncProcessorHolder())

        resolver.resolve(proxy.sessionContext, entity(proxy), DATA, null)

        assertTrue(resolver.fetchProgress.progress.value.isEmpty())
    }

    @Test
    fun resolveWhoseRelayFails_finishesItsFetch() = runTest {
        val proxy = TestProxy(schemaRegistry = createSyntheticTestRegistry())
        val relay = object : SyncRelay by MockSyncRelay(proxy.tContext) {
            override suspend fun fetchEntityBlocks(entityWireId: String): TResult<TList<SyncBlock>> =
                TResult.Failure.create(proxy.tContext, org.tenshu.core.GenericError.create(proxy.tContext, "down"))
        }
        val resolver = OnDemandResolutionImpl(relay, holderWithProcessor(proxy))

        val result = resolver.resolve(proxy.sessionContext, entity(proxy), DATA, null)

        assertTrue(result is TResult.Failure<*>)
        assertTrue(resolver.fetchProgress.progress.value.isEmpty())
    }

    @Test
    fun resolveThatThrows_finishesItsFetch() = runTest {
        val proxy = TestProxy(schemaRegistry = createSyntheticTestRegistry())
        val relay = object : SyncRelay by MockSyncRelay(proxy.tContext) {
            override suspend fun fetchEntityBlocks(entityWireId: String): TResult<TList<SyncBlock>> =
                throw IllegalStateException("relay exploded")
        }
        val resolver = OnDemandResolutionImpl(relay, holderWithProcessor(proxy))

        assertFailsWith<IllegalStateException> {
            resolver.resolve(proxy.sessionContext, entity(proxy), DATA, null)
        }
        assertTrue(resolver.fetchProgress.progress.value.isEmpty())
    }

    // ---- the stream op, over the wire ----

    @Test
    fun ticksArePushed_andTheStreamEndsWithTheFetch() = runTest(timeout = STREAM_TIMEOUT) {
        val resolution = idleResolution()
        // ⚠ A real scope: on the test's virtual clock the grace would lapse before the fetch below starts.
        val proxyScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val service = serviceOver(proxyWith(resolution, proxyScope, graceMs = 5_000L))

        val seen = MutableStateFlow(emptyList<Pair<Long, Long>>())
        val completed = MutableStateFlow(false)
        backgroundScope.launch(Dispatchers.Default) {
            service.contentFetchProgress(SyntheticTestData.ID, "/a.jpg", DATA)
                .collect { seen.value = seen.value + (it.writtenBytes.get() to it.totalBytes.get()) }
            completed.value = true
        }

        // The server's collector is subscribed, so the fetch below starts while it waits out the grace.
        waitUntil { resolution.fetchProgress.watchers.value == 1 }
        val fetch = resolution.fetchProgress.start(key)
        fetch.total(6_000L)
        fetch.written(2_000L)
        waitUntil { (2_000L to 6_000L) in seen.value }
        assertTrue(!completed.value, "still open while the fetch runs")

        resolution.fetchProgress.finish(fetch)
        waitUntil { completed.value }
        assertEquals(2_000L to 6_000L, seen.value.last())
        proxyScope.cancel()
    }

    @Test
    fun aFetchAlreadyRunningWhenSubscribed_isSeenAtOnce() = runTest(timeout = STREAM_TIMEOUT) {
        val resolution = idleResolution()
        val fetch = resolution.fetchProgress.start(key)
        fetch.total(6_000L)
        fetch.written(4_000L)
        val service = serviceOver(proxyWith(resolution, backgroundScope))

        val seen = MutableStateFlow(emptyList<Long>())
        backgroundScope.launch(Dispatchers.Default) {
            service.contentFetchProgress(SyntheticTestData.ID, "/a.jpg", DATA)
                .collect { seen.value = seen.value + it.writtenBytes.get() }
        }

        waitUntil { 4_000L in seen.value }
        resolution.fetchProgress.finish(fetch)
    }

    /** ⚠⚠ A viewer closed mid-download ends its stream, and that stops the server's collector while the fetch runs on. */
    @Test
    fun theClientEndingTheStream_stopsTheServerCollector_midFetch() = runTest(timeout = STREAM_TIMEOUT) {
        val resolution = idleResolution()
        val fetch = resolution.fetchProgress.start(key)
        fetch.total(6_000L)
        val proxyScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val service = serviceOver(proxyWith(resolution, proxyScope))

        val seen = MutableStateFlow(0)
        val viewer = backgroundScope.launch(Dispatchers.Default) {
            service.contentFetchProgress(SyntheticTestData.ID, "/a.jpg", DATA).collect { seen.value++ }
        }
        waitUntil { seen.value > 0 && resolution.fetchProgress.watchers.value == 1 }

        viewer.cancel()
        waitUntil { resolution.fetchProgress.watchers.value == 0 }
        assertTrue(resolution.fetchProgress.current(key) != null, "control: the fetch itself is still running")
        resolution.fetchProgress.finish(fetch)
        proxyScope.cancel()
    }

    /** ⚠⚠ A read that never fetches (the bytes were here) must END, or the server collector runs for good. */
    @Test
    fun noFetchStartingWithinTheGrace_endsTheStreamEmpty() = runTest(timeout = STREAM_TIMEOUT) {
        val resolution = idleResolution()
        val service = serviceOver(proxyWith(resolution, backgroundScope))

        val values = MutableStateFlow(0)
        val completed = MutableStateFlow(false)
        backgroundScope.launch(Dispatchers.Default) {
            service.contentFetchProgress(SyntheticTestData.ID, "/a.jpg", DATA).collect { values.value++ }
            completed.value = true
        }

        waitUntil { completed.value }
        assertEquals(0, values.value)
    }

    /** A resolver that reports nothing (a fake, or a wrapper that forgot to forward) ends the stream at once. */
    @Test
    fun aResolverWithoutProgress_endsTheStreamEmpty() = runTest(timeout = STREAM_TIMEOUT) {
        val silent = object : OnDemandResolution {
            override suspend fun resolve(
                sessionContext: org.tenshu.core.common.proxy.SessionContext,
                entityId: DataId,
                propertyId: String,
                params: TList<org.tenshu.core.Data>?,
            ): TResult<org.tenshu.core.Data?> = error("not used")
        }
        val service = serviceOver(proxyWith(silent, backgroundScope, graceMs = 60_000L))

        val completed = MutableStateFlow(false)
        backgroundScope.launch(Dispatchers.Default) {
            service.contentFetchProgress(SyntheticTestData.ID, "/a.jpg", DATA).collect { }
            completed.value = true
        }

        waitUntil { completed.value }
    }

    /**
     * ⚠⚠ An older Control: its registry has never heard of the op or its value type, so the request fails to decode
     * there, over the real binary wire, and comes back as the typed unsupported-operation failure. The client's flow
     * must complete empty, so the viewer falls back to its spinner rather than failing or hanging.
     */
    @Test
    fun aControlThatPredatesTheOp_completesTheFlowEmpty() = runTest(timeout = STREAM_TIMEOUT) {
        val olderControl = TestProxy(
            schemaRegistry = createSyntheticTestRegistry().apply { registerConfig(syncCommonWithoutTheOp()) },
            coroutineScope = backgroundScope,
        ).apply { admitSchemaSession("c1") }
        assertNull(olderControl.schemaRegistry.getSchema(ContentFetchProgress.ID), "control: the older Control lacks the op")

        val client = registry()
        val clientParser = BinaryParser(client, client)
        val replies = mutableListOf<TResult<Data>>()
        val overTheWire = object : AsyncTaskExecutor {
            override fun execute(task: TList<Data>): TResult<Data> = error("async only")
            override suspend fun executeAsync(task: TList<Data>): TResult<Data> {
                val bytes = BinarySerializer().serialize(
                    task,
                    isTopLevel = true,
                    expectedType = Type.create(baseSchema = TList.Schema),
                )
                val reply = olderControl.gateway.call("c1", bytes)
                return clientParser.parse<TResult<Data>>(reply, expectedType = Type.create(baseSchema = TResult.Schema))
                    .also { replies += it }
            }
        }
        val service = TenshuEnvironment(
            taskExecutor = overTheWire,
            schemaRegistry = client,
            requestChainFactory = { ctx -> LocalRequestChain(overTheWire, ctx) },
            // ⚠ Its interactors must reach the wire too: a TestProxy's context would answer in-process.
            tContext = createTestContext(
                schemaRegistry = client,
                interactorProvider = DefaultInteractorProvider(backgroundScope) { overTheWire },
            ),
        ).getService<SyncService>(SyncService.ID)

        val values = MutableStateFlow(0)
        val completed = MutableStateFlow(false)
        backgroundScope.launch(Dispatchers.Default) {
            service.contentFetchProgress(SyntheticTestData.ID, "/a.jpg", DATA).collect { values.value++ }
            completed.value = true
        }

        waitUntil { completed.value }
        assertEquals(0, values.value)
        val refusal = replies.first() as? TResult.Failure<*>
        assertEquals(UnsupportedOperationError.ID, refusal?.error?.id, "refused as unsupported, not some other failure")
    }

    /** The sync module as a Control built before `contentFetchProgress` registers it. */
    private fun syncCommonWithoutTheOp(): ModuleConfiguration {
        val dropped = setOf(ContentFetchProgress.ID, ContentFetchProgressValue.ID)
        return object : ModuleConfiguration by syncServiceCommonModule {
            override val typeMapping = syncServiceCommonModule.typeMapping.filterValues { it !in dropped }
            override val schemaMapping = syncServiceCommonModule.schemaMapping.filterKeys { it !in dropped }
            override val referenceMapping = syncServiceCommonModule.referenceMapping.filterKeys { it !in dropped }
        }
    }

    // ---- fixtures ----

    private fun entity(proxy: TestProxy): DataId =
        DataId.StringDataId.create(proxy.tContext, SyntheticTestData.ID, "/a.jpg")

    /** A personal processor whose wire ids resolve, so resolve reaches the relay fetch. */
    private fun holderWithProcessor(proxy: TestProxy): SyncProcessorHolder {
        proxy.schemaRegistry.registerConfig(syncServiceCommonModule)
        val crypto = proxy.tContext.syncCryptoManager()
        val sync = SyncManagerImpl(
            context = proxy.tContext,
            cryptoManager = crypto,
            storageDelegate = org.tenshu.core.common.delegate.InMemorySecureStorageDelegate(),
        ).apply { initialize("mock phrase") }
        val processor = SyncProcessor(
            wireIdResolver = WireIdResolver(sync),
            sessionContext = proxy.sessionContext,
            syncManager = sync,
            cryptoManager = crypto,
            tombstoneRegistry = TombstoneRegistry(proxy.sessionContext, wireIdFor = WireIdResolver(sync)::ofOrNull),
        )
        return SyncProcessorHolder().apply { this.processor = processor }
    }

    /** A resolver whose holder a test drives by hand. */
    private fun idleResolution() =
        OnDemandResolutionImpl(MockSyncRelay(TestProxy(schemaRegistry = createSyntheticTestRegistry()).tContext), SyncProcessorHolder())

    private fun registry() = createSyntheticTestRegistry().apply {
        registerConfig(syncServiceCommonModule)
        registerConfig(syncServiceClientModule)
    }

    private fun proxyWith(
        resolution: OnDemandResolution,
        scope: CoroutineScope,
        graceMs: Long = GRACE_MS,
    ): TestProxy = TestProxy(
        schemaRegistry = registry(),
        additionalComponents = mapOf(OnDemandResolution.ID to resolution),
        coroutineScope = scope,
    ).apply { additionalImplementations[ContentFetchProgress.ID] = ContentFetchProgressImplementation(graceMs) }

    private fun serviceOver(proxy: TestProxy): SyncService {
        val executor = LocalTaskExecutor(proxy.sessionContext)
        return TenshuEnvironment(
            taskExecutor = executor,
            schemaRegistry = proxy.schemaRegistry,
            requestChainFactory = { ctx -> LocalRequestChain(executor, ctx) },
            tContext = proxy.tContext,
        ).getService<SyncService>(SyncService.ID)
    }

    /** ⚠ The transport runs on real dispatchers, so waits are in real time. */
    private suspend fun waitUntil(condition: () -> Boolean) = withContext(Dispatchers.Default) {
        withTimeout(WAIT_MS) { while (!condition()) delay(POLL_MS) }
    }

    private companion object {
        const val DATA = "tenshu/file/file/data"
        const val THUMBNAIL = "tenshu/file/file/thumbnail"
        val STREAM_TIMEOUT = 30.seconds
        const val GRACE_MS = 500L
        const val WAIT_MS = 5_000L
        const val POLL_MS = 10L
    }
}
