package org.tenshu.storage.proxy

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.storeWideCopiesOf
import org.tenshu.identity.Entitlement
import org.tenshu.identity.common.identityServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `core-session-proxy-context.md` SC1b: the entitlement reader is one store-wide copy per proxy and
 * provider, so an entitlement saved through any session, the proxy caller or ingest re-derives the
 * figures, and a second session's call installs neither a second observer nor a second backstop.
 */
class EntitlementReaderStoreWideTest {

    private val owner = "owner-x"
    private val proxy = TestProxy(
        schemaRegistry = createSyntheticTestRegistry().also { it.registerConfig(identityServiceCommonModule) },
    )
    private val provider = EntitlementStorageProvider()
    private val sessions = listOf("app.control", "app.drive").map { clientId ->
        proxy.clientRegistry.getExecutionContext(clientId).also {
            it.initEntitlementStorageReader(provider = provider, ownerId = { owner }, now = { 5_000L })
        }
    }
    private val store = proxy.clientRegistry.proxy

    @Test
    fun theReaderIsOneCopyPerProviderOnTheProxy() {
        assertEquals(
            listOf("proxy"),
            storeWideCopiesOf(store, sessions + store.caller) {
                it is EntitlementFiguresReader && it.provider === provider
            },
        )
    }

    /** An entitlement ingested through the proxy caller, which no session's copy saw, flips the figures. */
    @Test
    fun anEntitlementIngestedThroughTheProxyCaller_flipsTheFigures() = runTest {
        store.caller.saveData(
            Entitlement.create(
                context = proxy.tContext,
                ownerId = owner,
                publisherId = "tenshu.dev",
                productId = EntitlementProducts.FREE,
                validFrom = 0L,
                validUntil = 10_000L,
                publisherSignature = ByteArray(0),
            ),
            WriteOrigin.SYNC_INGEST,
        )
        assertTrue(provider.observe().first().hasStorage)
    }
}
