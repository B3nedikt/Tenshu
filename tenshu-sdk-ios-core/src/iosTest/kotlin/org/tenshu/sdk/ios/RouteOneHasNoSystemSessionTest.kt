package org.tenshu.sdk.ios

import org.koin.core.qualifier.named
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.proxy.ClientRegistry
import org.tenshu.sync.proxy.SyncEngineHolder
import org.tenshu.sync.proxy.SyncSchedulerHolder
import platform.Foundation.NSTemporaryDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A route-1 app's graph mints **no** system session (`sync-runtime-process-owner.md` §5 and
 * "As built (P2c)"): its one session builds the sync engine and installs the process's work.
 *
 * The graph is [FirstPartyLocalRuntime.assembleBase], the assembly every route-1 app goes through,
 * which reuses the platform module Control assembles. Each app's `DeclaredServiceVersionsTest`
 * reads the same choice off its own graph.
 */
class RouteOneHasNoSystemSessionTest {

    /** Stops the graphs this class assembled (`TestGraphs`, `docs/testing-flakes.md`). */
    @AfterTest
    fun stopTestGraphs() = TestGraphs.stopAll()

    @Test
    fun aRouteOneGraphsRuntimeIsBuiltOnTheAppsOwnSession() {
        val runtime = FirstPartyLocalRuntime(
            FirstPartyLocalRuntime.Config(clientId = APP, secureStorageService = "test.$APP"),
        )
        val koin = runtime.assembleBase(
            replicaDirectory = NSTemporaryDirectory() + "route-one-no-system-session-" + Random.nextLong().toString(16),
            secureStorage = InMemorySecureStorageDelegate(),
        ).koin
        val registry = koin.get<ClientRegistry>()
        assertFalse(registry.mintSystemSession, "a route-1 graph turned the system session on")
        assertNull(registry.systemMintWait, "a route-1 graph has no system mint to wait for")

        val own = registry.getExecutionContext(koin.get<String>(named("platformPackageName")))

        assertNull(registry.systemContext())
        assertTrue(own.ownsProcessWork, "a route-1 app's one session must install the process's work")
        val built = assertNotNull(koin.get<SyncEngineHolder>().engine, "no sync engine was built")
        assertEquals(APP, built.builderClientId)
        assertSame(built.components.scheduler, koin.get<SyncSchedulerHolder>().scheduler)
    }

    private companion object {
        const val APP = "app.tenshu.fit.ios"
    }
}
