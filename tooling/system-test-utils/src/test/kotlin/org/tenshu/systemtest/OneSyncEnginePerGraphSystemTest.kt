package org.tenshu.systemtest

import kotlinx.coroutines.runBlocking
import org.tenshu.core.common.proxy.ClientRegistry
import org.tenshu.sync.proxy.SyncObserver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame

/**
 * The system-test wiring builds its sync engine as Control's hosts do: once per graph, on the
 * proxy's caller, inside the proxy's initialisation; each session attaches its part in the session
 * hook (`core-session-proxy-context.md`, "As built (SC3b)"). Two devices are two graphs, so two
 * engines, one each.
 */
class OneSyncEnginePerGraphSystemTest {

    @Test
    fun eachDevicesGraph_buildsOneEngine_andEverySessionAttaches() = runBlocking {
        val system = TestSystem.builder().build()
        try {
            val host = system.client("host", TestClientRole.RealmHost)
            val other = system.client("other", TestClientRole.JoiningDevice)

            for (device in listOf(host, other)) {
                val registry = device.clientRegistry
                val own = device.sessionContext
                val second = registry.getSessionContext("app.tenshu.second")
                val proxy = registry.proxy
                val engines = proxy.observerRegistry.snapshot().filterIsInstance<SyncObserver>()

                assertEquals(1, engines.size, "${device.deviceId}: one engine per graph")
                assertSame(proxy, own.proxy)
                val engine = engines.single()
                for (session in listOf(own, second)) {
                    assertNotSame(
                        engine.emitterFor(null),
                        engine.emitterFor(session.session),
                        "${device.deviceId}: ${session.clientId} did not attach",
                    )
                }
                assertEquals(ClientRegistry.SYSTEM_CLIENT_ID, proxy.caller.clientId)
            }
            val a = host.clientRegistry.proxy.observerRegistry.snapshot().filterIsInstance<SyncObserver>().single()
            val b = other.clientRegistry.proxy.observerRegistry.snapshot().filterIsInstance<SyncObserver>().single()
            assertNotSame(a, b, "two devices share one engine")
        } finally {
            system.shutdown()
        }
    }
}
