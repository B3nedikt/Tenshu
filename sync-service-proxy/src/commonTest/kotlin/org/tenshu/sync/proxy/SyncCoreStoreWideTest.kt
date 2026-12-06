package org.tenshu.sync.proxy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.proxy.DataObserver
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.LaneAwareDataObserver
import org.tenshu.core.common.proxy.Session
import org.tenshu.core.Data
import org.tenshu.core.id
import org.tenshu.core.entity.Entity
import org.tenshu.core.common.storeWideCopiesOf
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.file.common.fileServiceCommonModule
import org.tenshu.sync.common.syncServiceCommonModule
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.entity.DataId
import org.tenshu.identity.AdmissionCertGrant
import org.tenshu.identity.AdmissionKeyAnnouncement
import org.tenshu.identity.Device
import org.tenshu.identity.common.identityServiceCommonModule
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.SyncService
import org.tenshu.sync.common.admissionKeyAnnouncementMessage
import org.tenshu.sync.common.deviceIdForPublicKey

/**
 * `core-session-proxy-context.md` SC1b, group B: the sync core's store-wide observers are one copy
 * each, on the proxy's registry, installed by the session that builds the engine and by no later
 * session. A save through either app session, the proxy caller or ingest therefore reaches each
 * once: the proxy registry dispatches each of its observers once per save through any context
 * (`ProxyObserverRegistryTest`), and each is registered there once (below).
 *
 * Red before its move as `["control", "drive"]` (each session's own copy, and none for the proxy
 * caller's saves); red with the old registration left in place as `["proxy", "control", "drive"]`.
 */
class SyncCoreStoreWideTest {

    private class Fixture(scope: TestScope, holder: Boolean = true) {
        val proxy = TestProxy(
            schemaRegistry = createSyntheticTestRegistry(),
            coroutineScope = scope.backgroundScope,
        ).also {
            it.schemaRegistry.registerConfig(syncServiceCommonModule)
            it.schemaRegistry.registerConfig(fileServiceCommonModule)
            it.schemaRegistry.registerConfig(identityServiceCommonModule)
        }
        val crypto = proxy.tContext.syncCryptoManager()
        val syncManager = SyncManagerImpl(
            cryptoManager = crypto,
            storageDelegate = InMemorySecureStorageDelegate(),
            context = proxy.tContext,
        ).apply { initialize("mock phrase") }
        private val engine = SyncEngineHolder().takeIf { holder }
        private val processorHolder = SyncProcessorHolder()

        lateinit var engineComponents: SyncProxyComponents

        /** The session that builds the engine. */
        val control: ExecutionContext = init("control")

        /** A later session, which reuses the engine. */
        val drive: ExecutionContext = init("drive")

        val store get() = proxy.clientRegistry.proxy

        private fun init(clientId: String): ExecutionContext = wire(proxy.clientRegistry.getExecutionContext(clientId))

        /**
         * A session over the same store on ANOTHER proxy, sharing the one engine. No production host
         * does this today; its saves would not reach the engine's proxy registry.
         */
        fun sessionOnAnotherProxy(clientId: String, scope: TestScope): ExecutionContext {
            val registry = proxy.clientRegistry
            return wire(
                ExecutionContext(
                    context = registry.baseContext,
                    database = proxy.database,
                    traitResolver = registry.traitResolver,
                    implementationFactory = registry.implementationFactory,
                    clientConnection = registry.proxy.caller.clientConnection,
                    pureOperationRunner = registry.pureOperationRunner,
                    materializer = registry.materializer,
                    sessionScope = scope.backgroundScope,
                    clientId = clientId,
                )
            )
        }

        private fun wire(target: ExecutionContext): ExecutionContext =
            target.also { context ->
                val components = context.initSyncService(
                    syncManager,
                    crypto,
                    syncProcessorHolder = processorHolder,
                    engineHolder = engine,
                    // A relay factory is what installs the member self-bind observer.
                    grantedRelayFactory = { null },
                    startBackgroundLoops = false,
                    platformScheduler = NoOpPlatformScheduler,
                )
                if (!::engineComponents.isInitialized) engineComponents = components
            }

        private val pendingRef = ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(
                context = proxy.tContext,
                type = SyncBlock.ID,
                relationId = SyncService.Collections.PENDING_BLOCKS,
            ),
            isEntity = false,
            elementSchemaId = SyncBlock.ID,
        )

        fun pendingBlocks(): Int = proxy.database.getArrayData(pendingRef)?.toList()?.size ?: 0

        fun copiesOf(matches: (DataObserver) -> Boolean): List<String> =
            storeWideCopiesOf(store, listOf(control, drive, store.caller), matches)
    }

    private fun isGroupB(observer: DataObserver): Boolean =
        observer is DeviceRecordObserver ||
            observer is MembershipRecordObserver ||
            observer is AdmissionMigrationObserver ||
            observer is SharedRealmEndObserver ||
            observer is SharedRealmJoinObserver ||
            observer is MemberSelfBindObserver

    @Test
    fun theDeviceRecordObserverIsOneCopyOnTheProxy() = runTest {
        assertEquals(listOf("proxy"), Fixture(this).copiesOf { it is DeviceRecordObserver })
    }

    @Test
    fun theMembershipRecordObserverIsOneCopyOnTheProxy() = runTest {
        assertEquals(listOf("proxy"), Fixture(this).copiesOf { it is MembershipRecordObserver })
    }

    @Test
    fun theAdmissionMigrationObserverIsOneCopyOnTheProxy() = runTest {
        assertEquals(listOf("proxy"), Fixture(this).copiesOf { it is AdmissionMigrationObserver })
    }

    @Test
    fun theSharedRealmEndObserverIsOneCopyOnTheProxy() = runTest {
        assertEquals(listOf("proxy"), Fixture(this).copiesOf { it is SharedRealmEndObserver })
    }

    @Test
    fun theSharedRealmJoinObserverIsOneCopyOnTheProxy() = runTest {
        assertEquals(listOf("proxy"), Fixture(this).copiesOf { it is SharedRealmJoinObserver })
    }

    @Test
    fun theMemberSelfBindObserverIsOneCopyOnTheProxy() = runTest {
        assertEquals(listOf("proxy"), Fixture(this).copiesOf { it is MemberSelfBindObserver })
    }

    /** The restorer drives the store-wide join and self-bind observers, not a session's copy. */
    @Test
    fun theRestorerIsTheEnginesAndDrivesTheStoreWideObservers() = runTest {
        val fixture = Fixture(this)
        val restorer = assertNotNull(fixture.engineComponents.realmRegistry.restorer)
        val onProxy = fixture.store.observerRegistry.snapshot()
        assertTrue(onProxy.any { it === restorer.joinObserver }, "the restorer's join observer is not the proxy's")
        assertTrue(onProxy.any { it === restorer.selfBindObserver }, "the restorer's self-bind observer is not the proxy's")
    }

    /**
     * A session on another proxy than its engine's would reach none of the engine's observers, so its
     * saves would go unsealed and unindexed. No host builds one; reusing the engine from one is refused.
     */
    @Test
    fun aSessionOnAnotherProxyIsRefused() = runTest {
        val fixture = Fixture(this)
        val refused = assertFailsWith<IllegalStateException> { fixture.sessionOnAnotherProxy("mail", this) }
        assertTrue("another proxy" in refused.message.orEmpty(), refused.message)
        assertEquals(2, Regex("proxy@[0-9a-f]+").findAll(refused.message.orEmpty()).map { it.value }.distinct().count(), "names both proxies: ${refused.message}")
        assertEquals(listOf("proxy"), fixture.copiesOf { it is DeviceRecordObserver }, "and the engine's proxy keeps its one copy")
    }

    /** Records the session each save of [typeId] came from, as the lane-aware contract carries it. */
    private class Sources(private val typeId: String) : LaneAwareDataObserver {
        val seen = mutableListOf<Session?>()
        override fun onDataSaved(data: Data, origin: WriteOrigin, syncLaneId: String?) = Unit
        override fun onDataDeleted(dataId: DataId, origin: WriteOrigin) = Unit
        override fun prepareSave(data: Data, origin: WriteOrigin, source: Session?): Any? {
            if (((data as? Entity<*>)?.type?.get() ?: data.id) == typeId) seen += source
            return null
        }
    }

    /**
     * SC-Q1 by behaviour: a group B write a later session's save triggers is a write from no app, and
     * the engine's `SyncObserver` seals it. An announcement ingested through `drive` makes the owner's
     * `AdmissionMigrationObserver` mint a grant, a `USER` save through the proxy caller: it reaches the
     * engine with no `Session` and goes out as a block, from the engine's part. Through the context
     * that built the engine it carried that session (`control`).
     */
    @Test
    fun aGrantMintedForALaterSessionsSaveIsEmittedByTheEngine() = runTest {
        val fixture = Fixture(this)
        val engine = fixture.engineComponents
        engine.scheduler.tickOnce()
        engine.syncObserver.awaitEmitIdle()
        val before = fixture.pendingBlocks()
        val grants = Sources(AdmissionCertGrant.ID).also { fixture.store.observerRegistry.add(it) }

        val a4 = fixture.crypto.generateDeviceSigningKeyPair()
        val joiner = deviceIdForPublicKey(a4.publicKey)
        val a33 = fixture.crypto.generateDeviceSigningKeyPair().publicKey
        // Both ingested, so no session's SyncObserver emits them: any new block is the grant's.
        fixture.drive.saveData(Device.create(fixture.proxy.tContext, joiner, "Joiner", a4.publicKey), WriteOrigin.SYNC_INGEST)
        fixture.drive.saveData(
            AdmissionKeyAnnouncement.create(
                context = fixture.proxy.tContext,
                deviceId = joiner,
                publicKey = a33,
                signature = fixture.crypto.signEd25519(a4.privateKey, admissionKeyAnnouncementMessage(joiner, a33)),
            ),
            WriteOrigin.SYNC_INGEST,
        )
        assertNotNull(
            fixture.proxy.database.getData(DataId.StringDataId.create(fixture.proxy.tContext, AdmissionCertGrant.ID, joiner)),
            "precondition: the owner minted a grant",
        )
        engine.syncObserver.awaitEmitIdle()

        assertTrue(fixture.pendingBlocks() > before, "the grant was saved but the engine never emitted it")
        assertEquals(listOf<Session?>(null), grants.seen, "the grant was not a write from no app")
    }

    /**
     * Every group B observer, and the restorer that drives two of them, writes through the proxy
     * caller. Pinned by construction for the ones whose writes no test can tell apart by behaviour:
     * the device and membership record observers only delete, at `SYNC_INGEST`, and a delete carries
     * no session; the join, self-bind and end observers' writes need a shared realm to trigger.
     */
    @Test
    fun theGroupBObserversWriteThroughTheProxyCaller() = runTest {
        val fixture = Fixture(this)
        val caller = fixture.store.caller
        val onProxy = fixture.store.observerRegistry.snapshot()
        val writers = listOf(
            onProxy.filterIsInstance<DeviceRecordObserver>().single().executionContext,
            onProxy.filterIsInstance<MembershipRecordObserver>().single().executionContext,
            onProxy.filterIsInstance<AdmissionMigrationObserver>().single().executionContext,
            onProxy.filterIsInstance<SharedRealmEndObserver>().single().executionContext,
            onProxy.filterIsInstance<SharedRealmJoinObserver>().single().executionContext,
            onProxy.filterIsInstance<MemberSelfBindObserver>().single().executionContext,
            assertNotNull(fixture.engineComponents.realmRegistry.restorer).executionContext,
        )
        writers.forEachIndexed { i, writer -> assertSame(caller, writer, "writer $i is not the proxy caller") }
    }

    /**
     * The share reconciler writes through the proxy caller too. Pinned by construction: its writes
     * need an owned shared realm with a placed folder, which the engine's own wiring cannot be driven
     * to here; `ShareReconcilerTest` covers what it writes.
     */
    @Test
    fun theShareReconcilerWritesThroughTheProxyCaller() = runTest {
        val fixture = Fixture(this)
        val reconciler = assertNotNull(fixture.engineComponents.realmRegistry.shareReconciler)
        assertSame(fixture.store.caller, reconciler.executionContext)
    }

    /**
     * With no engine holder (tests, legacy wirings) every `initSyncService` builds an engine. A second
     * engine on the same proxy replaces the first's copies rather than adding its own beside them:
     * each save would otherwise reach both, and two admission observers would each mint a grant for
     * one announcement. The copy left is the newer engine's (`SharedRealmRestoreTest` restarts so).
     */
    @Test
    fun aSecondEngineOnOneProxyReplacesTheFirstsCopies() = runTest {
        val fixture = Fixture(this, holder = false)
        assertEquals(listOf("proxy"), fixture.copiesOf { it is AdmissionMigrationObserver })
        assertEquals(listOf("proxy"), fixture.copiesOf { it is DeviceRecordObserver })
        val firstsJoin = assertNotNull(fixture.engineComponents.realmRegistry.restorer).joinObserver
        assertTrue(fixture.store.observerRegistry.snapshot().none { it === firstsJoin }, "the first engine's copy is still on the proxy")
    }

    /**
     * ⚠ The replaced engine's tombstone registry and share reconciler leave with its other copies:
     * left behind, each save would be indexed twice, and the old reconciler, which writes through the
     * proxy caller, would place the same shared folder a second time.
     */
    @Test
    fun aSecondEngineOnOneProxyReplacesTheFirstsTombstoneRegistryAndShareReconciler() = runTest {
        val fixture = Fixture(this, holder = false)
        assertEquals(listOf("proxy"), fixture.copiesOf { it is TombstoneRegistry }, "tombstone registries")
        assertEquals(listOf("proxy"), fixture.copiesOf { it is ShareReconciler }, "share reconcilers")
    }

    /** It is the engine's: it leaves the proxy's registry when the engine's scope ends. */
    @Test
    fun theStoreWideObserversLeaveWithTheEngine() = runTest {
        val fixture = Fixture(this)
        fixture.control.sessionScope.cancel()
        testScheduler.runCurrent()
        assertEquals(emptyList(), fixture.copiesOf(::isGroupB))
    }
}
