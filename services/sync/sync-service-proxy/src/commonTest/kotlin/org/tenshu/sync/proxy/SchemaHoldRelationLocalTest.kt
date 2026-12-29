package org.tenshu.sync.proxy

import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.TENSHU_STORAGE_FORMAT_VERSION
import org.tenshu.core.common.TenshuEnvironment
import org.tenshu.core.common.schema.ServiceVersion
import org.tenshu.core.common.schema.VersionVector
import org.tenshu.sync.common.RealmSchemaEpoch
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.proxy.LocalTaskExecutor
import org.tenshu.core.common.request.LocalRequestChain
import org.tenshu.sync.SyncService
import org.tenshu.sync.client.heldServices
import org.tenshu.sync.client.holdsNow
import org.tenshu.sync.client.schemaHold
import org.tenshu.sync.client.syncServiceClientModule
import org.tenshu.sync.common.syncServiceCommonModule
import org.tenshu.sync.heldServices
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The hold status row end to end on one proxy (`core-schema-fence-relaxation.md` §4.6): the
 * fence publishes what [SchemaHold] holds, and an app's read returns the part of it the app
 * itself declares. That narrowing is the whole rule for which app shows a banner.
 */
class SchemaHoldRelationLocalTest {

    private val leafService = "test/hold/leafService"
    private val leafVersion = 3

    /** The realm's epoch row, as a peer's announce leaves it. */
    private fun TestProxy.seedEpoch(leaf: Int) {
        sessionContext.database.saveData(
            RealmSchemaEpoch.create(
                context = tContext,
                epochId = RealmRegistry.epochKeyFor(null),
                versions = VersionVector.create(
                    context = tContext,
                    coreVersion = TENSHU_STORAGE_FORMAT_VERSION,
                    services = listOf(ServiceVersion.create(tContext, leafService, leaf)),
                ),
            ),
        )
    }

    @Test
    fun anAppReadsTheHeldServicesItDeclares_andNoOthers() = runTest {
        val proxy = TestProxy(schemaRegistry = createSyntheticTestRegistry())
        proxy.schemaRegistry.registerConfig(syncServiceCommonModule)
        proxy.schemaRegistry.registerConfig(syncServiceClientModule)
        proxy.schemaRegistry.registerConfig(holdLeafModule)
        val hold = SchemaHold(proxy.sessionContext)
        val fence = SchemaPullFence(proxy.sessionContext, hold = hold)
        val service = environmentFor(proxy).getService<SyncService>(SyncService.ID)

        assertNull(service.schemaHold().first(), "no row before the first verdict: unknown, not 'nothing held'")
        assertEquals(emptyList(), service.heldServices(proxy.schemaRegistry).first())
        assertFalse(service.holdsNow(leafService), "no row holds nothing")

        proxy.seedEpoch(leafVersion + 1)
        fence.evaluate()

        // A writer nobody asked for asks once, with no flow to wait on.
        assertTrue(service.holdsNow(leafService))
        assertFalse(service.holdsNow("test/other"))

        // Control's read: every held service.
        assertEquals(listOf(leafService), service.schemaHold().filterNotNull().first().heldServices())
        // An app whose banner speaks for the service, by id or by everything it declares.
        assertEquals(listOf(leafService), service.heldServices(listOf(leafService, "test/other")).first { it.isNotEmpty() })
        assertEquals(listOf(leafService), service.heldServices(proxy.schemaRegistry).first { it.isNotEmpty() })
        // An app that only reads it beside its own data shows nothing: its words would be false.
        val others = service.heldServices(listOf("test/other")).first()
        assertEquals(emptyList(), others)
        val other = createSyntheticTestRegistry().apply { registerConfig(syncServiceCommonModule) }
        assertEquals(emptyList(), service.heldServices(other).first())

        proxy.seedEpoch(leafVersion)
        fence.evaluate()
        assertEquals(emptyList(), service.heldServices(proxy.schemaRegistry).first { it.isEmpty() })
        assertFalse(service.holdsNow(leafService))
        assertEquals(emptyList(), service.schemaHold().filterNotNull().first { it.heldServices().isEmpty() }.heldServices())
    }

    /**
     * What the proxy does at start, before any tick: with the epoch already ahead, the row an
     * app asks is written with the gate, so a writer at launch is not told "nothing held".
     */
    @Test
    fun theRowIsWrittenAtStart_beforeAnyVerdict() = runTest {
        val proxy = TestProxy(schemaRegistry = createSyntheticTestRegistry())
        proxy.schemaRegistry.registerConfig(syncServiceCommonModule)
        proxy.schemaRegistry.registerConfig(syncServiceClientModule)
        proxy.schemaRegistry.registerConfig(holdLeafModule)
        val service = environmentFor(proxy).getService<SyncService>(SyncService.ID)
        proxy.seedEpoch(leafVersion + 1)

        SchemaPullFence(proxy.sessionContext, hold = SchemaHold(proxy.sessionContext)).apply {
            primeHold()
            publishHold()
        }

        assertTrue(service.holdsNow(leafService))
    }

    private fun environmentFor(proxy: TestProxy): TenshuEnvironment {
        val executor = LocalTaskExecutor(proxy.sessionContext)
        return TenshuEnvironment(
            taskExecutor = executor,
            schemaRegistry = proxy.schemaRegistry,
            requestChainFactory = { ctx -> LocalRequestChain(executor, ctx) },
            tContext = proxy.tContext,
        )
    }
}
