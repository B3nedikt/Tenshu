package org.tenshu.storage.proxy

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.identity.Entitlement
import org.tenshu.identity.common.identityServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [EntitlementStorageProvider.rederive]: an entitlement **another process** wrote into a shared store
 * trips no observer in this one (iOS route 1: Control mints it into the shared replica while an app
 * runs), and with the owner unchanged the backstop never re-reads it either. Writing straight to the
 * database, below the observers, stands in for that other process.
 */
class EntitlementReaderRederiveTest {

    private fun entitlement(proxy: TestProxy) = Entitlement.create(
        context = proxy.tContext,
        ownerId = "owner-x",
        publisherId = "tenshu.dev",
        productId = EntitlementProducts.FREE,
        validFrom = 0L,
        validUntil = 10_000L,
        publisherSignature = ByteArray(0),
    )

    @Test
    fun aRowAnotherProcessWrote_isReadOnRederive() = runTest {
        val registry = createSyntheticTestRegistry().also { it.registerConfig(identityServiceCommonModule) }
        val proxy = TestProxy(schemaRegistry = registry)
        val provider = EntitlementStorageProvider()
        proxy.sessionContext.initEntitlementStorageReader(
            provider = provider,
            ownerId = { "owner-x" },
            now = { 5_000L },
            scope = backgroundScope,
        )
        assertFalse(provider.observe().first().hasStorage, "no account yet")

        proxy.sessionContext.database.saveData(entitlement(proxy))
        runCurrent()
        assertFalse(
            provider.observe().first().hasStorage,
            "the precondition: nothing in this process saw the other's write",
        )

        provider.rederive()
        runCurrent()
        assertTrue(provider.observe().first().hasStorage, "a re-derive reads the row the other process wrote")
    }

    @Test
    fun beforeAReaderIsInstalled_rederiveDoesNothing() = runTest {
        val provider = EntitlementStorageProvider()
        provider.rederive()
        assertFalse(provider.observe().first().hasStorage)
    }
}
