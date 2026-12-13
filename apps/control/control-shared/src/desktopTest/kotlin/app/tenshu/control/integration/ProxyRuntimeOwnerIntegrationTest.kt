package app.tenshu.control.integration

import app.tenshu.control.data.SyncPauseState
import app.tenshu.control.integration.utils.startAppIntegrationKoin
import app.tenshu.control.integration.utils.stopAppIntegrationKoin
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.koin.core.context.GlobalContext
import org.koin.dsl.module
import org.tenshu.core.common.proxy.ClientRegistry
import org.tenshu.core.common.proxy.ProxyGateway
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.File
import org.tenshu.core.file.Folder
import org.tenshu.sync.proxy.SyncEngine
import org.tenshu.sync.proxy.SyncEngineHolder
import org.tenshu.sync.proxy.SyncSchedulerHolder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Desktop Control's real wiring builds **the sync engine on the proxy's caller, inside the proxy's
 * initialisation**, and every session attaches its own part of it in the session hook
 * (`core-session-proxy-context.md`, "As built (SC3b)").
 *
 * ⚠⚠ The case this pins is an ordering. The process work builds a `ConstraintSyncGate` a few
 * statements before `initSyncService`, and the gate starts a collector that reads preferences
 * through the in-process client. That client's first use mints Control's own session on another
 * thread, which waits for the proxy's initialisation to return before its hook runs; a hook that
 * ran first would find no engine to attach to.
 */
class ProxyRuntimeOwnerIntegrationTest {

    @After
    fun tearDown() = stopAppIntegrationKoin()

    private fun runtime(): SyncEngine =
        assertNotNull(GlobalContext.get().get<SyncEngineHolder>().engine, "no sync engine was built")

    private fun registry(): ClientRegistry = GlobalContext.get().get()

    /**
     * A session's saves go to its own part, not to the engine's: the hook attached it.
     *
     * ⚠ Waits for the session's hook first. Control's session is often minted by the constraint
     * gate's collector on another thread, and [ClientRegistry.getSessionContext] hands it to this
     * thread as soon as it is published, which is before its hook has attached it.
     */
    private fun assertAttached(clientId: String, sessionIdentity: Any? = null) {
        val minted = registry().getSessionContext(clientId, sessionIdentity)
        val context = runBlocking { registry().awaitInitializedSession(clientId) }
        assertSame(minted, context, "$clientId's session was replaced while the test read it")
        val session = assertNotNull(context?.session)
        val observer = runtime().components.syncObserver
        assertNotSame(observer.emitterFor(null), observer.emitterFor(session), "$clientId's session has no part of the engine")
    }

    @Test
    fun theRuntimeIsBuiltOnTheProxysCaller_onEveryStart_andControlsSessionAttaches() {
        repeat(STARTS) { start ->
            startAppIntegrationKoin(clientId = CONTROL)
            assertEquals(ClientRegistry.SYSTEM_CLIENT_ID, runtime().builderClientId, "start $start")
            assertAttached(CONTROL)
            stopAppIntegrationKoin()
        }
    }

    /**
     * The same start with the race window held open: the proxy's initialisation stops for
     * [HOLD_MS] right after its gate started collecting and before its `initSyncService`. That is
     * long enough for Control's session to be minted and initialised many times over, so if
     * anything lets that session's hook run before the engine exists, it does.
     *
     * The stop is the first resolution of `SyncPauseState`, which the hook looks up between the
     * two; nothing in production is changed to make room for it.
     */
    @Test
    fun theRuntimeIsBuiltOnTheProxysCaller_withItsInitialisationHeldOpenWhileTheGateCollects() {
        val held = AtomicBoolean(false)
        val pause = SyncPauseState()
        startAppIntegrationKoin(
            clientId = CONTROL,
            additionalModules = listOf(
                module {
                    // ⚠ A factory, not a single: a single's first resolution holds its own lock, and
                    // the client session's hook would queue behind the sleep instead of racing it.
                    factory<SyncPauseState> {
                        // wall-clock: the pause is the race window being held open.
                        if (held.compareAndSet(false, true)) Thread.sleep(HOLD_MS)
                        pause
                    }
                },
            ),
        )

        assertTrue(held.get(), "the hook no longer resolves SyncPauseState; this test holds nothing open")
        assertEquals(ClientRegistry.SYSTEM_CLIENT_ID, runtime().builderClientId)
        assertAttached(CONTROL)
    }

    /** Desktop: an app that reconnects replaces its session. The runtime is not that session's. */
    @Test
    fun appsConnectingReconnectingAndLeaving_keepTheOneRuntime() {
        startAppIntegrationKoin(clientId = CONTROL)
        val first = runtime()
        val registry = registry()

        registry.getSessionContext("app.tenshu.drive", sessionIdentity = 1)
        registry.getSessionContext("app.tenshu.drive", sessionIdentity = 2)
        registry.getSessionContext("app.tenshu.photos", sessionIdentity = 1)
        registry.unregisterClient("app.tenshu.photos")
        registry.unregisterClient("app.tenshu.drive")
        registry.unregisterClient(CONTROL)
        assertAttached("app.tenshu.drive", sessionIdentity = 3)

        assertSame(first, runtime(), "a session's coming or going replaced the runtime")
        assertTrue(first.isAlive(), "the runtime ended with an app's session")
        assertSame(
            first.components.scheduler,
            GlobalContext.get().get<SyncSchedulerHolder>().scheduler,
            "the scheduler holder names another scheduler than the runtime's",
        )
    }

    /**
     * The runtime ingests through the proxy's caller, and a folder tombstone from a peer deletes the
     * folder's row and nothing else: it is the file service's reaper, a store-wide observer the
     * proxy's initialisation installs, that removes what was under it.
     */
    @Test
    fun anIngestedFolderDelete_onTheProxysCaller_reapsTheFoldersDescendants() {
        startAppIntegrationKoin(clientId = CONTROL)
        val system = registry().proxy.caller
        fun fileId(path: String): DataId = DataId.StringDataId.create(context = system.context, type = File.ID, keyValue = path)
        system.saveData(Folder.create(system.context, "/bucket", files = emptyList()))
        system.saveData(Folder.create(system.context, "/bucket/sub", files = emptyList()))
        system.saveData(File.create(system.context, "/bucket/sub/nested.jpg"))
        assertNotNull(system.database.getData(fileId("/bucket/sub/nested.jpg")), "fixture")

        // What `SyncProcessor` does with a peer's tombstone: the tombstoned row, nothing beneath it.
        system.deleteData(fileId("/bucket"), origin = WriteOrigin.SYNC_INGEST)

        assertNull(system.database.getData(fileId("/bucket/sub")), "a child folder outlived its ingested parent delete")
        assertNull(system.database.getData(fileId("/bucket/sub/nested.jpg")), "a grandchild outlived it")
    }

    /** The exit path of desktop Control and of the Hub: nothing of the runtime outlives the join. */
    @Test
    fun shutdownAndJoin_returnsWithTheRuntimesScopeComplete() {
        startAppIntegrationKoin(clientId = CONTROL)
        val runtime = runtime()
        val proxyScope = registry().proxy.scope
        assertTrue(runtime.isAlive())

        runBlocking { GlobalContext.get().get<ProxyGateway>().shutdownAndJoin() }

        assertTrue(proxyScope.coroutineContext[Job]!!.isCompleted, "the proxy's work was still running")
        assertFalse(runtime.isAlive())
    }

    private companion object {
        const val CONTROL = "app.tenshu.control"
        const val STARTS = 5
        const val HOLD_MS = 1_500L
    }
}
