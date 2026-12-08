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
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame

/**
 * A route-1 app's graph builds its sync engine as Control's does: on the proxy's caller, inside the
 * proxy's initialisation, with the app's one session attaching its part in the session hook
 * (`core-session-proxy-context.md`, "As built (SC3b)").
 *
 * The graph is [FirstPartyLocalRuntime.assembleBase], the assembly every route-1 app goes through,
 * which reuses the platform module Control assembles. It binds the wait step too: the thread inside
 * the proxy's attempt can be parked at the shared store's gate, which only the main thread reopens.
 */
class RouteOneProxyInitializationTest {

    /** Stops the graphs this class assembled (`TestGraphs`, `docs/testing-flakes.md`). */
    @AfterTest
    fun stopTestGraphs() = TestGraphs.stopAll()

    @Test
    fun aRouteOneGraphsRuntimeIsBuiltOnTheProxysCaller_andTheAppsSessionAttaches() {
        val runtime = FirstPartyLocalRuntime(
            FirstPartyLocalRuntime.Config(clientId = APP, secureStorageService = "test.$APP"),
        )
        val koin = runtime.assembleBase(
            replicaDirectory = NSTemporaryDirectory() + "route-one-proxy-initialization-" + Random.nextLong().toString(16),
            secureStorage = InMemorySecureStorageDelegate(),
        ).koin
        val registry = koin.get<ClientRegistry>()
        assertNotNull(registry.proxyInitWait, "a route-1 graph binds no step for a wait on the proxy's initialisation")

        val own = registry.getSessionContext(koin.get<String>(named("platformPackageName")))

        val built = assertNotNull(koin.get<SyncEngineHolder>().engine, "no sync engine was built")
        assertEquals(ClientRegistry.SYSTEM_CLIENT_ID, built.builderClientId, "the runtime was built on the app's session")
        assertSame(built.components.scheduler, koin.get<SyncSchedulerHolder>().scheduler)
        val observer = built.components.syncObserver
        assertNotSame(observer.emitterFor(null), observer.emitterFor(own.session), "the app's session did not attach")
    }

    private companion object {
        const val APP = "app.tenshu.fit.ios"
    }
}
