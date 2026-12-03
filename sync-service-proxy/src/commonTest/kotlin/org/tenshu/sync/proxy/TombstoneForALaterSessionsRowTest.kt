package org.tenshu.sync.proxy

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.File
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.file.common.fileServiceCommonModule
import org.tenshu.sync.DeleteBlock
import org.tenshu.sync.common.EnvelopeAuth
import org.tenshu.sync.common.syncServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull

/**
 * A peer's delete must remove a row whichever **client session** of this process saved it.
 *
 * One sync engine serves every session ([SyncEngineHolder]), and with it one
 * [TombstoneRegistry]: the index an incoming tombstone's wire name is resolved through. That index
 * is filled from saves, and `ExecutionContext.observerRegistry` is per session, so the registry has
 * to observe **every** session's context. Observing only the one that built the runtime leaves a
 * row an app saved through its own session with no entry, and the tombstone for it resolves to
 * nothing and deletes nothing, silently and for good: the mail outbox entry a paired device queued
 * stayed on it after another device had delivered and dropped it.
 *
 * ⚠ Nothing else fills the gap for a last-writer-wins row. The relay's echo of the device's own
 * block is refused as not newer than the local write, so it is never saved through the runtime's
 * context either.
 */
class TombstoneForALaterSessionsRowTest {

    private class Fixture(scope: TestScope) {
        val proxy = TestProxy(schemaRegistry = createSyntheticTestRegistry(), coroutineScope = scope.backgroundScope)
            .also {
                it.schemaRegistry.registerConfig(syncServiceCommonModule)
                it.schemaRegistry.registerConfig(fileServiceCommonModule)
            }
        private val crypto = proxy.tContext.syncCryptoManager()
        val syncManager = SyncManagerImpl(
            cryptoManager = crypto,
            storageDelegate = InMemorySecureStorageDelegate(),
            context = proxy.tContext,
        ).apply { initialize("mock phrase") }
        private val runtime = SyncEngineHolder()
        private val processorHolder = SyncProcessorHolder()

        /** A client session wired as a host wires each one: the same holder, so one runtime. */
        fun session(clientId: String): ExecutionContext =
            proxy.clientRegistry.getExecutionContext(clientId).also {
                it.initSyncService(
                    syncManager,
                    crypto,
                    syncProcessorHolder = processorHolder,
                    engineHolder = runtime,
                    startBackgroundLoops = false,
                    platformScheduler = NoOpPlatformScheduler,
                )
            }

        fun fileId(path: String): DataId = DataId.StringDataId.create(proxy.tContext, File.ID, path)

        fun row(path: String) = proxy.database.getData(fileId(path))

        /** A peer's tombstone for [path], stamped after everything this device has written. */
        fun ingestTombstoneFor(path: String) {
            val keys = requireNotNull(syncManager.getDerivedKeys())
            requireNotNull(processorHolder.processor).processDeleteBlock(
                EnvelopeAuth.tagTombstone(
                    proxy.tContext,
                    DeleteBlock.create(
                        context = proxy.tContext,
                        blockId = "delete-$path",
                        ownerId = requireNotNull(syncManager.currentOwnerId),
                        hlc = syncManager.hlcManager.tick(),
                        targetEntityIdHash = fileId(path).wireIdIn(syncManager),
                        targetEntityType = File.ID,
                    ),
                    keys.sharedIdentityKey,
                )
            )
        }
    }

    @Test
    fun aTombstoneDeletesARowSavedThroughALaterSession() = runTest {
        val fixture = Fixture(this)
        val first = fixture.session("control")
        val later = fixture.session("mail")
        assertNotSame(first.observerRegistry, later.observerRegistry, "the fixture must model two sessions")

        later.saveData(File.create(fixture.proxy.tContext, "/queued-by-the-app"))
        assertNotNull(fixture.row("/queued-by-the-app"))

        fixture.ingestTombstoneFor("/queued-by-the-app")

        assertNull(fixture.row("/queued-by-the-app"), "a row saved through a later client session survived its tombstone")
    }

    /** The control: the same row saved through the session that built the runtime. */
    @Test
    fun aTombstoneDeletesARowSavedThroughTheSessionThatBuiltTheRuntime() = runTest {
        val fixture = Fixture(this)
        val first = fixture.session("control")
        fixture.session("mail")

        first.saveData(File.create(fixture.proxy.tContext, "/queued-by-control"))
        fixture.ingestTombstoneFor("/queued-by-control")

        assertNull(fixture.row("/queued-by-control"))
    }
}
