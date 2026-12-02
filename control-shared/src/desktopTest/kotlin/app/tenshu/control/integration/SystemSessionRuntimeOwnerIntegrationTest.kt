package app.tenshu.control.integration

import app.tenshu.control.data.SyncPauseState
import app.tenshu.control.di.MINT_SYSTEM_SESSION
import app.tenshu.control.integration.utils.startAppIntegrationKoin
import app.tenshu.control.integration.utils.stopAppIntegrationKoin
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.koin.core.context.GlobalContext
import org.koin.core.qualifier.named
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
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Desktop Control's real wiring mints a system session, and **the sync engine is built on it**
 * (`sync-runtime-process-owner.md`, the as-built section for the desktop flip).
 *
 * ⚠⚠ The case this pins is an election, not a setting. The desktop hook builds a
 * `ConstraintSyncGate` a few statements before `initSyncService`, and the gate starts a collector
 * that reads preferences through the in-process client. That client's first use mints Control's
 * own CLIENT session on another thread, whose hook runs through to its own `initSyncService`.
 * Whichever of the two reaches the election first owns the runtime, and a runtime on Control's
 * client session is a runtime on a context the flip exists to get away from.
 */
class SystemSessionRuntimeOwnerIntegrationTest {

    @After
    fun tearDown() = stopAppIntegrationKoin()

    private fun runtime(): SyncEngine =
        assertNotNull(GlobalContext.get().get<SyncEngineHolder>().engine, "no sync engine was built")

    private fun registry(): ClientRegistry = GlobalContext.get().get()

    @Test
    fun theRuntimeIsBuiltOnTheSystemSession_onEveryStart() {
        repeat(STARTS) { start ->
            startAppIntegrationKoin(clientId = CONTROL)
            assertEquals(ClientRegistry.SYSTEM_CLIENT_ID, runtime().builderClientId, "start $start")
        }
    }

    /**
     * The same start with the race window held open: the system session's hook stops for
     * [HOLD_MS] right after its gate started collecting and before its `initSyncService`. That is
     * long enough for Control's client session to be minted and initialised many times over, so if
     * anything lets that session reach the election, it gets there first.
     *
     * The stop is the first resolution of `SyncPauseState`, which the hook looks up between the
     * two; nothing in production is changed to make room for it.
     */
    @Test
    fun theRuntimeIsBuiltOnTheSystemSession_withItsHookHeldOpenWhileTheGateCollects() {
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
    }

    /** The flag is the host's choice: with it off, the same wiring elects the first client, as before. */
    @Test
    fun withTheSystemSessionOff_theFirstClientSessionBuildsTheRuntime() {
        startAppIntegrationKoin(
            clientId = CONTROL,
            additionalModules = listOf(module { single(named(MINT_SYSTEM_SESSION)) { false } }),
        )

        assertNull(registry().systemContext())
        assertEquals(CONTROL, runtime().builderClientId)
    }

    /** Desktop: an app that reconnects replaces its session. The runtime is not that session's. */
    @Test
    fun appsConnectingReconnectingAndLeaving_keepTheOneRuntime() {
        startAppIntegrationKoin(clientId = CONTROL)
        val first = runtime()
        val registry = registry()

        registry.getExecutionContext("app.tenshu.drive", sessionIdentity = 1)
        registry.getExecutionContext("app.tenshu.drive", sessionIdentity = 2)
        registry.getExecutionContext("app.tenshu.photos", sessionIdentity = 1)
        registry.unregisterClient("app.tenshu.photos")
        registry.unregisterClient("app.tenshu.drive")
        registry.unregisterClient(CONTROL)

        assertSame(first, runtime(), "a session's coming or going replaced the runtime")
        assertTrue(first.isAlive(), "the runtime ended with an app's session")
        assertSame(
            first.components.scheduler,
            GlobalContext.get().get<SyncSchedulerHolder>().scheduler,
            "the scheduler holder names another scheduler than the runtime's",
        )
    }

    /**
     * The runtime ingests through the system context, and a save or delete fires only the
     * observers registered on the context it went through. So the per-context part of the hook has
     * to have run there: a folder tombstone from a peer deletes the folder's row and nothing else,
     * and it is the file service's reaper, installed per context, that removes what was under it.
     */
    @Test
    fun anIngestedFolderDelete_onTheSystemContext_reapsTheFoldersDescendants() {
        startAppIntegrationKoin(clientId = CONTROL)
        val system = assertNotNull(registry().systemContext())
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
        val system = assertNotNull(registry().systemContext())
        assertTrue(runtime.isAlive())

        runBlocking { GlobalContext.get().get<ProxyGateway>().shutdownAndJoin() }

        assertTrue(system.sessionScope.coroutineContext[Job]!!.isCompleted, "the system session's work was still running")
        assertFalse(runtime.isAlive())
    }

    private companion object {
        const val CONTROL = "app.tenshu.control"
        const val STARTS = 5
        const val HOLD_MS = 1_500L
    }
}
