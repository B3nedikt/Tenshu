package org.tenshu.sync.proxy

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.sync.common.syncServiceCommonModule
import kotlin.test.AfterTest
import org.tenshu.core.common.proxy.ExecutionContext
import kotlin.test.Test
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * One sync engine per process, N observers (`drive-upload-progress.md` P3;
 * `docs/tech-debt.md` *"Every client session runs its own SyncScheduler"*).
 *
 * `ClientRegistry` runs the platform initialisation once per **connected app**, so before this
 * every app stood up its own `SyncScheduler` and `SyncHealthHolder`. They all published into the
 * same single-row status relations — last-writer-wins, with a freshly built holder emitting
 * `SyncHealthFigures()` defaults before its first tick — and, since the plane split, all drained
 * the same `PENDING_CONTENT_EMITS` journal, so one deferred file could upload several times.
 *
 * The observers are store-wide: one copy on the proxy's registry, which a save through any
 * session reaches (`core-session-proxy-context.md` §2).
 */
class SyncEngineElectionTest {

    private lateinit var proxy: TestProxy

    /**
     * ⚠ A `CoroutineScope` extension rather than a field initialiser, so the [TestProxy] rides the
     * caller's `TestScope`. [initSession] runs `initSyncService`, which starts a `SyncScheduler` and
     * a 1-second `ScheduleDrainLoop` on the session scope — and a field initialiser has no scope to
     * tie them to, so they outlived the class and threw into whatever `runTest` ran next
     * (`docs/tech-debt.md` fix-item 5).
     */
    private fun CoroutineScope.setup() {
        proxy = TestProxy(
            schemaRegistry = createSyntheticTestRegistry(),
            coroutineScope = this,
        ).also { it.schemaRegistry.registerConfig(syncServiceCommonModule) }
    }

    /**
     * `runTest`, with [setup] already run. Every test in this class needs the fixture, so the
     * call belongs here once rather than as the first line of each body.
     *
     * ⚠⚠ It cannot be an `@BeforeTest`, and that is the whole point: [setup] takes a
     * `CoroutineScope` receiver so the [TestProxy] rides the **`TestScope`**, and `@BeforeTest`
     * runs outside `runTest` where no such scope exists. Nor can the teardown move to
     * `@AfterTest` — this is `commonTest`, where `@AfterTest` returns `Unit` and cannot suspend,
     * and `runBlocking` does not exist. Letting `runTest` own the proxy is what cancels the
     * `SyncScheduler` and 1-second `ScheduleDrainLoop` that `initSyncService` starts
     * (`docs/tech-debt.md` fix-item 5). Same shape as `:maps-shared-logic`'s `vmTest`.
     */
    private fun syncTest(body: suspend TestScope.() -> Unit): TestResult = runTest {
        setup()
        body()
    }

    private val holder = SyncEngineHolder()
    private val built = mutableListOf<SyncProxyComponents>()

    private fun initSession(context: ExecutionContext = proxy.executionContext): SyncProxyComponents {
        val crypto = proxy.tContext.syncCryptoManager()
        val syncManager = SyncManagerImpl(
            cryptoManager = crypto,
            storageDelegate = InMemorySecureStorageDelegate(),
            context = proxy.tContext,
        )
        syncManager.initialize("mock phrase")
        return context.initSyncService(
            syncManager,
            crypto,
            engineHolder = holder,
            platformScheduler = NoOpPlatformScheduler,
        ).also { built += it }
    }

    @AfterTest
    fun tearDown() {
        built.forEach {
            it.scheduler.stop()
            it.scheduleDrainLoop.stop()
        }
    }

    @Test
    fun theSecondSessionReusesTheOneScheduler() = syncTest {
        val first = initSession()
        val second = initSession()

        assertSame(
            first.scheduler,
            second.scheduler,
            "a second client session must reuse the process's scheduler, not start a rival one",
        )
    }

    @Test
    fun theSecondSessionReusesTheOneHealthHolder() = syncTest {
        val first = initSession()
        val second = initSession()

        // The specific mechanism behind the flickering banner: two holders publishing into one
        // single-row relation, the newer one emitting defaults before its first tick.
        assertSame(
            first.syncHealthHolder,
            second.syncHealthHolder,
            "one writer per single-row status relation",
        )
    }

    @Test
    fun theSecondSessionReusesTheSharedRegistries() = syncTest {
        val first = initSession()
        val second = initSession()

        assertSame(first.realmRegistry, second.realmRegistry, "one realm registry")
        assertSame(first.tombstoneRegistry, second.tombstoneRegistry, "one tombstone registry")
        assertSame(first.tombstoneCascades, second.tombstoneCascades, "one cascade registry the shared drain reads (§9.14)")
        assertSame(first.scheduleDrainLoop, second.scheduleDrainLoop, "one schedule drain loop")
    }

    /**
     * The counterpart claim: the engine has **one** observer, on the proxy's registry, so it sees
     * every session's saves; what stays per session is its part of it (the emit queue a session's
     * waits and task lanes are on). The session that built the engine uses the engine's own part.
     */
    @Test
    fun theSessionsShareOneObserver_eachLaterSessionWithAPartOfItsOwn() = syncTest {
        val first = initSession(proxy.clientRegistry.getExecutionContext("first"))
        val second = initSession(proxy.clientRegistry.getExecutionContext("second"))

        assertSame(first.syncObserver, second.syncObserver, "the engine's observer is not one")
        assertSame(first.syncObserver.enginePart, first.sessionEmitter, "the building session has a part beside the engine's")
        assertNotSame(first.sessionEmitter, second.sessionEmitter, "a later session has no part of its own")
    }

    @Test
    fun withoutAHolderEverySessionBuildsItsOwnRuntime() = syncTest {
        // The legacy/test path (no holder supplied) is unchanged: tests and single-session wirings
        // that call this directly still get a complete runtime each time.
        val crypto = proxy.tContext.syncCryptoManager()
        fun standalone(): SyncProxyComponents {
            val syncManager = SyncManagerImpl(
                cryptoManager = crypto,
                storageDelegate = InMemorySecureStorageDelegate(),
                context = proxy.tContext,
            )
            syncManager.initialize("mock phrase")
            return proxy.executionContext.initSyncService(syncManager, crypto, platformScheduler = NoOpPlatformScheduler).also { built += it }
        }

        assertNotSame(
            standalone().scheduler,
            standalone().scheduler,
            "no holder ⇒ previous behaviour, so existing callers and tests are unaffected",
        )
    }

    @Test
    fun theRuntimeIsPublishedOnlyAfterItIsFullyBuilt() = syncTest {
        assertTrue(holder.engine == null, "nothing published before the first session")
        val first = initSession()
        assertSame(
            first.scheduler,
            holder.engine?.components?.scheduler,
            "the published runtime is the one the first session returned",
        )
    }
}
