@file:OptIn(SharedReplicaPlatformApi::class, kotlinx.cinterop.ExperimentalForeignApi::class)

package org.tenshu.sdk.ios

import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.impl.UnixInstantDto
import org.tenshu.core.common.parser.BinarySerializer
import org.tenshu.core.common.proxy.db.sqlite.ReplicaBuild
import org.tenshu.core.common.proxy.db.sqlite.ReplicaLimits
import org.tenshu.core.common.proxy.db.sqlite.ReplicaOpenResult
import org.tenshu.core.common.proxy.db.sqlite.SharedReplicaDeletion
import org.tenshu.core.common.proxy.db.sqlite.SharedReplicaPlatformApi
import org.tenshu.core.common.proxy.db.sqlite.SharedReplicaStore
import org.tenshu.core.common.proxy.db.sqlite.SharedReplicaWipeStart
import org.tenshu.core.common.relation.relationReference
import org.tenshu.core.Data
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.core.time.HybridLogicalClock
import org.tenshu.core.timeline.Moment
import org.tenshu.core.timeline.SubjectKind
import org.tenshu.core.timeline.SubjectRef
import org.tenshu.core.timeline.TimelineService
import org.tenshu.sync.DataBlockPayload
import org.tenshu.sync.DeltaBatchPayload
import org.tenshu.sync.SyncDelta
import org.tenshu.sync.common.BlockPayloadEnvelope
import org.tenshu.sync.common.EnvelopeAuth
import org.tenshu.sync.common.SemanticMergerRegistry
import org.tenshu.sync.common.syncServiceCommonModule
import org.tenshu.sync.proxy.SyncManagerImpl
import org.tenshu.sync.proxy.SyncProcessor
import org.tenshu.sync.proxy.WireIdResolver
import org.tenshu.timeline.proxy.initTimelineService
import org.tenshu.timeline.test.createTimelineProxy
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSThread
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A peer's `Moment` ingested by the real [SyncProcessor] over the real iOS SQLite replica lands in
 * the store **and** in `TimelineService.Relations.MOMENTS`, the relation Timeline and Mia read
 * (`sync-device-catch-up.md` §13). The JVM tests of the same path run on an in-memory store and never on
 * Kotlin/Native, and `SyncProcessor` drops a payload that fails to decode without a line, so a
 * K/N-only decode failure would look exactly like "moments never arrived". Every name is made up.
 */
class MomentIngestSharedReplicaTest {

    private val build = ReplicaBuild(coreVersion = 22, coreFloor = 22, services = mapOf("example/timeline" to 1), serviceFloors = mapOf("example/timeline" to 1))

    private class App : UiKitApplication {
        private val main: NSThread = NSThread.currentThread
        // ⚠ `==`, never `===`, on an NSThread (K/N).
        override val isMainThread: Boolean get() = NSThread.currentThread == main
        private var nextId = 0uL
        override fun isInBackground(): Boolean = false
        override fun beginBackgroundTask(name: String, onExpired: () -> Unit): ULong? = ++nextId
        override fun endBackgroundTask(id: ULong) = Unit
        override fun backgroundTimeRemainingSeconds(): Double = Double.MAX_VALUE
        override fun observeLifecycle(onDidEnterBackground: () -> Unit, onWillEnterForeground: () -> Unit) = Unit
        override fun runOnMainAsync(block: () -> Unit) = Unit
        override fun isProtectedDataAvailable(): Boolean = true
        override fun observeProtectedData(onChange: (Boolean) -> Unit) = Unit
    }

    private class Seams : SharedReplicaBinding.Seams {
        private val main: NSThread = NSThread.currentThread
        override val isMainThread: Boolean get() = NSThread.currentThread == main
        override fun isAppExtension(): Boolean = false
        override fun open(directory: String, build: ReplicaBuild, steps: org.tenshu.core.common.proxy.db.sqlite.ReplicaMigrationSteps, appName: String, foreground: Boolean, protectedDataAvailable: () -> Boolean): ReplicaOpenResult =
            SharedReplicaBinding.PlatformSeams.open(directory, build, steps, appName, foreground, protectedDataAvailable)
        override fun startWipe(directory: String, build: ReplicaBuild, appName: String, reason: String, protectedDataAvailable: () -> Boolean, beforeHandOff: (jobId: Long) -> Unit): SharedReplicaWipeStart =
            SharedReplicaBinding.PlatformSeams.startWipe(directory, build, appName, reason, protectedDataAvailable, beforeHandOff)
        override fun deleteFiles(directory: String): SharedReplicaDeletion = SharedReplicaBinding.PlatformSeams.deleteFiles(directory)
    }

    private fun sqliteStore(): SharedReplicaStore {
        val directory = NSTemporaryDirectory() + "moment-ingest-" + Random.nextLong().toString(16) + "/replica"
        NSFileManager.defaultManager.createDirectoryAtPath(directory, true, null, null)
        val app = App()
        val binding = SharedReplicaBinding(
            directory = directory,
            appName = "app.example.timeline",
            seams = Seams(),
            adapterFactory = { onJobOutcome ->
                SharedReplicaUiKitAdapter(
                    app = app,
                    queue = DispatchReplicaWorkerQueue("org.tenshu.replica.worker.moment-ingest-" + Random.nextLong().toString(16)),
                    log = {},
                    onJobOutcome = onJobOutcome,
                )
            },
            limits = ReplicaLimits(holdMaxMs = 30_000),
        )
        binding.installAtLaunch()
        return binding.open(build)
    }

    private class Harness(val proxy: TestProxy, val processor: SyncProcessor, val seal: (String, Long, Data) -> org.tenshu.sync.SyncBlock)

    private fun harness(): Harness {
        val store = sqliteStore() // on the test's thread: `installAtLaunch` is main-only
        val proxy = createTimelineProxy(objectStore = store, lock = store.databaseLock)
        proxy.schemaRegistry.registerConfig(syncServiceCommonModule)
        val mergers = SemanticMergerRegistry()
        proxy.sessionContext.initTimelineService(mergers) // production registers MomentMerger here
        val crypto = proxy.tContext.syncCryptoManager()
        val syncManager = SyncManagerImpl(context = proxy.tContext, cryptoManager = crypto, storageDelegate = InMemorySecureStorageDelegate())
        syncManager.initialize("mock phrase")
        val keys = syncManager.getDerivedKeys()!!
        val processor = SyncProcessor(
            wireIdResolver = WireIdResolver(syncManager),
            sessionContext = proxy.sessionContext,
            syncManager = syncManager,
            cryptoManager = crypto,
            mergerRegistry = mergers,
        )
        val serializer = BinarySerializer()
        val seal = { blockId: String, at: Long, payload: Data ->
            EnvelopeAuth.sealSyncBlock(
                crypto = crypto,
                context = proxy.tContext,
                blockId = blockId,
                ownerId = "user-1",
                hlc = HybridLogicalClock.create(proxy.tContext, at, 0, "device-android"),
                targetEntityIdHash = null,
                plaintext = BlockPayloadEnvelope.seal(serializer.serialize(payload), proxy.versionStampBytes()),
                identityKey = keys.sharedIdentityKey,
            )
        }
        return Harness(proxy, processor, seal)
    }

    /** 2026-10-14T00:00:00Z — an October visit, as Mia was asked about. */
    private val october = 1_791_936_000_000L

    private fun visit(h: Harness, i: Int): Moment {
        val at = october + i * 3_600_000L
        return Moment.create(
            context = h.proxy.tContext,
            momentId = "gv:ChIJexample$i:$at",
            timestamp = UnixInstantDto(at),
            kind = Moment.MomentKind.VISIT,
            title = "Example place $i",
            subject = SubjectRef.create(h.proxy.tContext, SubjectKind.PLACE, "ChIJexample$i"),
            durationSec = 1_800,
            sources = listOf("google"),
        )
    }

    private fun relationMomentIds(h: Harness): Set<String> {
        val ctx = h.proxy.sessionContext
        return ctx.database.getArrayData(ctx.relationReference(TimelineService.Relations.MOMENTS))
            .orEmpty()
            .filterIsInstance<Moment>()
            .map { it.momentId.get() }
            .toSet()
    }

    @Test
    fun aPeersMomentBlockLandsInTheMomentsRelation() {
        val h = harness()
        val moment = visit(h, 0)
        h.processor.processSyncBlock(
            h.seal("block-moment", october + 10_000, DataBlockPayload.create(context = h.proxy.tContext, propertyId = null, value = moment)),
        )
        assertEquals(setOf(moment.momentId.get()), relationMomentIds(h))
    }

    /** Android's Takeout import and capture write through a task lane, so moments travel batched. */
    @Test
    fun aPeersBatchOfMomentsLandsInTheMomentsRelation() {
        val h = harness()
        val moments = List(50) { visit(h, it) }
        val batch = DeltaBatchPayload.create(
            context = h.proxy.tContext,
            deltas = moments.mapIndexed { i, m ->
                SyncDelta.create(
                    context = h.proxy.tContext,
                    hlc = HybridLogicalClock.create(h.proxy.tContext, october + 10_000 + i, 0, "device-android"),
                    value = m,
                    deltaId = "d$i",
                )
            },
        )
        h.processor.processSyncBlock(h.seal("block-batch", october + 20_000, batch))
        assertEquals(moments.map { it.momentId.get() }.toSet(), relationMomentIds(h))
    }
}
