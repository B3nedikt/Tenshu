package org.tenshu.sync.proxy

import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.File
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.file.common.fileServiceCommonModule
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.SyncService
import org.tenshu.sync.common.syncServiceCommonModule

/**
 * ⚠⚠ A shared realm's key rotation first waits for what the rotating session saved to be sealed,
 * under the key it was saved under (`SharedRealmGrantManager.drainOwnEmitters`). The session's
 * saves are on its part of the engine's one `SyncObserver`, which is on the proxy's registry and
 * not on the session's own: the wait has to find it there.
 */
class RotationDrainsTheSessionsPartTest {

    private class Fixture(scope: TestScope) {
        val proxy = TestProxy(schemaRegistry = createSyntheticTestRegistry(), coroutineScope = scope.backgroundScope)
            .also {
                it.schemaRegistry.registerConfig(syncServiceCommonModule)
                it.schemaRegistry.registerConfig(fileServiceCommonModule)
            }
        val crypto = proxy.tContext.syncCryptoManager()
        val syncManager = SyncManagerImpl(
            cryptoManager = crypto,
            storageDelegate = InMemorySecureStorageDelegate(),
            context = proxy.tContext,
        ).apply { initialize("mock phrase") }
        private val engine = SyncEngineHolder()
        private val processors = SyncProcessorHolder()
        private val lag = Lagging(scope)

        /** A session; a [lagging] one's consumer (the engine's part, for the session that builds the engine) runs a few turns late. */
        fun session(clientId: String, lagging: Boolean): Pair<ExecutionContext, SyncProxyComponents> {
            val context = proxy.clientRegistry.getExecutionContext(clientId)
            return context to context.initSyncService(
                syncManager,
                crypto,
                coroutineScope = if (lagging) CoroutineScope(context.sessionScope.coroutineContext + lag) else null,
                syncProcessorHolder = processors,
                engineHolder = engine,
                startBackgroundLoops = false,
                platformScheduler = NoOpPlatformScheduler,
            )
        }

        private val pending = ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(proxy.tContext, SyncBlock.ID, SyncService.Collections.PENDING_BLOCKS),
            isEntity = false,
            elementSchemaId = SyncBlock.ID,
        )

        fun pendingBlocks() = proxy.database.getArrayData(pending)?.toList()?.size ?: 0

        fun grants(context: ExecutionContext, components: SyncProxyComponents) = SharedRealmGrantManager(
            executionContext = context,
            syncManager = syncManager,
            cryptoManager = crypto,
            relay = MockSyncRelay(proxy.tContext, simulateLatency = false),
            realmRegistry = components.realmRegistry,
            grantedRelayFactory = { null },
            nowMs = { 0L },
        )
    }

    @Test
    fun theRotationsDrain_waitsForASaveQueuedOnTheSessionsPart() = runTest {
        val fixture = Fixture(this)
        fixture.session("control", lagging = false)
        // ⚠ Its consumer runs a few turns late, so a drain that waited on nothing returns first.
        val (drive, driveComponents) = fixture.session("drive", lagging = true)
        drive.saveData(File.create(fixture.proxy.tContext, "/warm-up"))
        driveComponents.sessionEmitter.awaitEmitIdle()
        val before = fixture.pendingBlocks()
        val grants = fixture.grants(drive, driveComponents)

        drive.saveData(File.create(fixture.proxy.tContext, "/saved-before-the-rotation"))
        val drained = grants.drainOwnEmitters()

        assertTrue(drained, "the drain did not say it drained")
        assertEquals(before + 1, fixture.pendingBlocks(), "the rotation's drain returned before the session's save was sealed")
    }

    /**
     * ⚠⚠ A write no app made (the proxy caller's: the share reconciler's rows, the policy observers'
     * derived writes) is on the engine's part, not the rotating session's. The drain waits for it too,
     * or it is sealed under the new key, unreadable to a device that holds only the old one.
     */
    @Test
    fun theRotationsDrain_waitsForAProxyCallersSaveQueuedOnTheEnginesPart() = runTest {
        val fixture = Fixture(this)
        // ⚠ The engine's part runs on the building session's scope, a few turns late.
        val (_, controlComponents) = fixture.session("control", lagging = true)
        val (drive, driveComponents) = fixture.session("drive", lagging = false)
        val caller = fixture.proxy.clientRegistry.proxy.caller
        caller.saveData(File.create(fixture.proxy.tContext, "/warm-up"))
        controlComponents.syncObserver.awaitEmitIdle()
        val before = fixture.pendingBlocks()
        val grants = fixture.grants(drive, driveComponents)

        caller.saveData(File.create(fixture.proxy.tContext, "/derived-before-the-rotation"))
        val drained = grants.drainOwnEmitters()

        assertTrue(drained, "the drain did not say it drained")
        assertEquals(before + 1, fixture.pendingBlocks(), "the rotation's drain returned before the proxy caller's save was sealed")
    }

    /** Hands each resumption on only after [HOPS] turns of the test dispatcher. */
    private class Lagging(scope: TestScope) : CoroutineDispatcher() {
        private val dispatcher = checkNotNull(scope.coroutineContext[ContinuationInterceptor] as? CoroutineDispatcher)

        override fun dispatch(context: CoroutineContext, block: Runnable) = hop(context, block, HOPS)

        private fun hop(context: CoroutineContext, block: Runnable, left: Int) {
            if (left == 0) dispatcher.dispatch(context, block)
            else dispatcher.dispatch(context, Runnable { hop(context, block, left - 1) })
        }

        private companion object {
            const val HOPS = 6
        }
    }
}
