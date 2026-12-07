package app.tenshu.sdk

import app.tenshu.sdk.internal.JsRuntime
import kotlinx.coroutines.await
import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.proxy.ClientRegistry
import org.tenshu.sync.proxy.SyncObserver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame

/**
 * The web runtime builds its sync engine as Control's hosts do: once per graph, on the proxy's
 * caller, with every plugin's `initialize` inside the proxy's initialisation; its session attaches
 * its part in the session hook (`core-session-proxy-context.md`, "As built (SC3b)").
 */
class ProxyInitializationJsTest : SdkRuntimeTest() {

    @Test
    fun theRuntimeBuildsOneEngine_andItsSessionAttaches() = runTest {
        TenshuSdk.awaitReady().await()
        val context = JsRuntime.sessionContext
        val proxy = JsRuntime.clientRegistry.proxy
        val engines = proxy.observerRegistry.snapshot().filterIsInstance<SyncObserver>()

        assertEquals(1, engines.size, "one engine per graph")
        assertSame(proxy, context.proxy)
        assertEquals(ClientRegistry.SYSTEM_CLIENT_ID, proxy.caller.clientId)
        val engine = engines.single()
        assertNotSame(engine.emitterFor(null), engine.emitterFor(context.session), "the runtime's session did not attach")
    }
}
