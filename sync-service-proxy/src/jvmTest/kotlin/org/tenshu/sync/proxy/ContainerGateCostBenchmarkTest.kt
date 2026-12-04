package org.tenshu.sync.proxy

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.tenshu.core.Data
import org.tenshu.core.common.TestDatabaseLock
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.parser.BinarySerializer
import org.tenshu.core.common.proxy.db.DatabaseLock
import org.tenshu.core.common.proxy.db.InMemoryObjectStore
import org.tenshu.core.common.proxy.db.ObjectStore
import org.tenshu.core.common.proxy.db.ReentrantLockDatabaseLock
import org.tenshu.core.common.proxy.db.openSqliteObjectStore
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.File
import org.tenshu.core.file.Folder
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.core.time.HybridLogicalClock
import org.tenshu.file.common.fileServiceCommonModule
import org.tenshu.file.proxy.FolderMerger
import org.tenshu.file.proxy.initFileService
import org.tenshu.sync.DataBlockPayload
import org.tenshu.sync.DeleteBlock
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.common.BlockPayloadEnvelope
import org.tenshu.sync.common.EnvelopeAuth
import org.tenshu.sync.common.SemanticMergerRegistry
import org.tenshu.sync.common.SubtreeReapOrdering
import org.tenshu.sync.common.TombstoneEmitter
import org.tenshu.sync.common.TombstoneEmitterHolder
import org.tenshu.sync.common.syncServiceCommonModule
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * **What the container gate (`SyncProcessor.diedWithAContainer`) adds to a large ingest.**
 *
 * The gate ends early only on a device that has recorded no tombstone a container could be the
 * target of. One ingested non-device delete is enough to lose that exit, and from then on every
 * file block walks its folder chain and asks [TombstoneRegistry.deletionPointOf] for each ancestor:
 * a keyed hash and two point reads, neither cached on a miss, in a nested transaction of its own.
 * Each configuration is therefore ingested twice through the real
 * [SyncProcessor.processSyncBlock] — **exit** (no tombstone recorded) and **walk** (one unrelated
 * `TombstoneWireType.NON_DEVICE` tombstone recorded, so every lookup misses) — and the difference
 * is the gate.
 *
 * Two tests:
 *
 * - [theWalkAddsTwoPointReadsAndTwoNestedTransactionsPerAncestor] runs in the normal suite and asserts the
 *   **counts** alone (point reads, nested transactions), which are deterministic.
 * - [containerGateCost_onALargeIngest] is the measurement. ⚠ Wall-clock, so it asserts nothing
 *   about time and is **opt-in**, like `FilteredWindowFusionBenchmarkTest`:
 *
 * ```
 * TENSHU_CONTAINER_GATE_BENCH=20000 ./gradlew :sync-service-proxy:jvmTest \
 *     --tests org.tenshu.sync.proxy.ContainerGateCostBenchmarkTest
 * ```
 *
 * The number is the file blocks timed per run; `TENSHU_CONTAINER_GATE_BENCH_RUNS` (default 5) is
 * the runs each median is taken over. Results print to stdout as `GATE-BENCH` lines.
 *
 * ⚠⚠ **Three stores, because a miss does not cost the same on each.** `InMemoryObjectStore` and
 * the JVM `SqliteObjectStore` both answer an absent key from memory (the latter from its resident
 * `knownHashes` set — no SQLite hit), so on Android and desktop the walk's reads are map probes.
 * The iOS shared replica has no such set: a miss there is a real
 * `SELECT data FROM objects WHERE hash = ?`. That store cannot be built off macOS, so the third
 * variant **emulates** it: the JVM SQLite store with every absent answer also paying that
 * statement against a side table ([SqliteMissProbe]). It is an estimate of the iOS shape on this
 * machine's SQLite, not a measurement of an iPhone.
 *
 * JVM-only because `SqliteObjectStore` is.
 */
class ContainerGateCostBenchmarkTest {

    private companion object {
        /** Files per leaf folder — each leaf has its own chain, so ancestors repeat this often. */
        const val FILES_PER_FOLDER = 100
        const val WARMUP_BLOCKS = 2_000
        const val SEAL_SLICE = 1_000
        const val SIDE_TABLE_ROWS = 200_000
        val DEPTHS = listOf(1, 4, 8)
    }

    private enum class StoreKind(val label: String) {
        MEMORY("in-memory"),
        SQLITE("sqlite (JVM)"),
        SQLITE_DISK_MISS("sqlite + SELECT per miss"),
    }

    /** One `SELECT` per absent key, against a table the size of a large realm's store. */
    private class SqliteMissProbe(path: String, rows: Int) {
        private val connection: SQLiteConnection = BundledSQLiteDriver().open(path)
        private val read: SQLiteStatement

        init {
            connection.execSQL("PRAGMA journal_mode=WAL")
            connection.execSQL("CREATE TABLE objects (hash INTEGER PRIMARY KEY, type TEXT NOT NULL, data BLOB NOT NULL)")
            connection.execSQL("BEGIN")
            val insert = connection.prepare("INSERT OR IGNORE INTO objects (hash, type, data) VALUES (?, ?, ?)")
            val random = Random(7)
            val filler = ByteArray(160)
            repeat(rows) {
                insert.bindLong(1, random.nextLong())
                insert.bindText(2, "bench/filler")
                insert.bindBlob(3, filler)
                insert.step()
                insert.reset()
            }
            insert.close()
            connection.execSQL("COMMIT")
            read = connection.prepare("SELECT data FROM objects WHERE hash = ?")
        }

        @Synchronized
        fun miss(hash: Long) {
            read.bindLong(1, hash)
            read.step()
            read.reset()
        }

        @Synchronized
        fun close() {
            read.close()
            connection.close()
        }
    }

    /** Counts the point reads that reach the store, and optionally makes an absent answer pay. */
    private class CountingStore(
        private val delegate: ObjectStore,
        private val missProbe: SqliteMissProbe?,
    ) : ObjectStore by delegate {
        val reads = AtomicLong()
        val misses = AtomicLong()

        /** Commit barriers: `DatabaseImpl.transaction` sends one as it ends, nested or not. */
        val barriers = AtomicLong()

        override fun flushBarrier() {
            barriers.incrementAndGet()
            delegate.flushBarrier()
        }

        /** The harness's own barrier, kept out of the count. */
        fun drain() = delegate.flushBarrier()

        override fun getObject(dataIdHash: Long): ObjectStore.DbEntry? {
            reads.incrementAndGet()
            val entry = delegate.getObject(dataIdHash)
            if (entry == null) absent(dataIdHash)
            return entry
        }

        override fun hasObject(dataIdHash: Long): Boolean {
            reads.incrementAndGet()
            val present = delegate.hasObject(dataIdHash)
            if (!present) absent(dataIdHash)
            return present
        }

        private fun absent(dataIdHash: Long) {
            misses.incrementAndGet()
            missProbe?.miss(dataIdHash)
        }

        fun reset() {
            reads.set(0)
            misses.set(0)
            barriers.set(0)
        }
    }

    /** The harness of `FolderRecreatedOverTombstoneTest`, over a chosen store. */
    private class Rig(kind: StoreKind) {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val directory = if (kind == StoreKind.MEMORY) null else createTempDirectory("container-gate-bench").toFile()
        private val missProbe = if (kind == StoreKind.SQLITE_DISK_MISS) {
            SqliteMissProbe(requireNotNull(directory).resolve("misses.db").path, SIDE_TABLE_ROWS)
        } else {
            null
        }
        val store = CountingStore(
            delegate = when (kind) {
                StoreKind.MEMORY -> InMemoryObjectStore()
                else -> runBlocking { openSqliteObjectStore(requireNotNull(directory).resolve("objects.db").path, scope) }
            },
            missProbe = missProbe,
        )
        private val lock: DatabaseLock = if (kind == StoreKind.MEMORY) TestDatabaseLock() else ReentrantLockDatabaseLock()
        private val testProxy = TestProxy(
            schemaRegistry = createSyntheticTestRegistry(),
            coroutineScope = scope,
            objectStore = store,
            lock = lock,
        ).apply {
            schemaRegistry.registerConfig(syncServiceCommonModule)
            schemaRegistry.registerConfig(fileServiceCommonModule)
        }
        private val tContext = testProxy.tContext
        private val crypto = tContext.syncCryptoManager()
        private val syncManager = SyncManagerImpl(
            context = tContext,
            cryptoManager = crypto,
            storageDelegate = InMemorySecureStorageDelegate(),
        ).apply { initialize("mock phrase") }
        private val keys = requireNotNull(syncManager.getDerivedKeys())
        private val serializer = BinarySerializer()
        val registry = TombstoneRegistry(
            executionContext = testProxy.executionContext,
            wireIdFor = WireIdResolver(syncManager)::ofOrNull,
            localEventHlc = { syncManager.hlcManager.tick() },
        )
        val processor = SyncProcessor(
            wireIdResolver = WireIdResolver(syncManager),
            executionContext = testProxy.executionContext,
            syncManager = syncManager,
            cryptoManager = crypto,
            tombstoneRegistry = registry,
            mergerRegistry = SemanticMergerRegistry().apply { register(FolderMerger()) },
        )

        init {
            testProxy.executionContext.addDataObserver(registry)
            val holder = TombstoneEmitterHolder().apply {
                emitter = object : TombstoneEmitter {
                    override val reapOrdering: SubtreeReapOrdering = registry
                    override fun emit(targetEntityIdHash: String, targetEntityType: String, revokedDeviceId: String?): String? = null
                    override fun emit(targetEntityId: DataId, targetEntityType: String, revokedDeviceId: String?): String? = null
                }
            }
            testProxy.executionContext.initFileService(tombstoneEmitterHolder = holder)
        }

        private val wireIds = WireIdResolver(syncManager)

        /** The keyed hash alone: what the gate computes per ancestor before it reads anything. */
        fun wireId(dataId: DataId): String? = wireIds.ofOrNull(dataId)

        fun id(path: String): DataId = DataId.StringDataId.create(context = tContext, type = File.ID, keyValue = path)

        fun row(path: String): Data? = testProxy.database.getData(id(path))

        private fun hlc(atMillis: Long) = HybridLogicalClock.create(tContext, atMillis, 0, "device-remote")

        private fun block(value: Data, atMillis: Long, blockId: String): SyncBlock =
            EnvelopeAuth.sealSyncBlock(
                crypto = crypto,
                context = tContext,
                blockId = blockId,
                ownerId = "user-1",
                hlc = hlc(atMillis),
                targetEntityIdHash = null,
                plaintext = BlockPayloadEnvelope.seal(
                    serializer.serialize(DataBlockPayload.create(context = tContext, propertyId = null, value = value)),
                    testProxy.versionStampBytes(),
                ),
                identityKey = keys.sharedIdentityKey,
            )

        fun fileBlock(path: String, atMillis: Long): SyncBlock = block(File.create(tContext, path), atMillis, "file-$path")

        fun ingestFolder(path: String, atMillis: Long) =
            processor.processSyncBlock(block(Folder.create(tContext, path, files = emptyList()), atMillis, "folder-$path"))

        /** A peer's tombstone for a row this device never held: recorded, and it targets nothing. */
        fun ingestUnrelatedTombstone() = processor.processDeleteBlock(
            EnvelopeAuth.tagTombstone(
                tContext,
                DeleteBlock.create(
                    context = tContext,
                    blockId = "delete-unrelated",
                    ownerId = "user-1",
                    hlc = hlc(5L),
                    targetEntityIdHash = checkNotNull(WireIdResolver(syncManager).ofOrNull(id("/deleted-elsewhere.txt"))),
                    targetEntityType = TombstoneWireType.NON_DEVICE,
                ),
                keys.sharedIdentityKey,
            ),
        )

        fun close() {
            store.drain()
            scope.cancel()
            missProbe?.close()
            directory?.deleteRecursively()
        }
    }

    private class Sample(
        val nanosPerBlock: Double,
        val readsPerBlock: Double,
        val missesPerBlock: Double,
        val barriersPerBlock: Double,
        /** The gate's lookups alone, per ancestor: `deletionPointOf` on a miss. Walk runs only. */
        val nanosPerLookup: Double,
        /** The share of [nanosPerLookup] that is the wire id's keyed hash, with no read. */
        val nanosPerHash: Double,
    )

    /** `/g<n>/d2/…/d<depth>` — every leaf has a chain of its own, [depth] folders below the root. */
    private fun leafFolder(group: Int, depth: Int): String = buildString {
        append("/g").append(group)
        for (level in 2..depth) append("/d").append(level)
    }

    private fun ancestorsOf(path: String): List<String> = buildList {
        var current = path
        while (current != "/") {
            current = current.substringBeforeLast("/").ifEmpty { "/" }
            add(current)
        }
    }

    private fun runOnce(kind: StoreKind, depth: Int, files: Int, warmup: Int, walk: Boolean): Sample {
        val rig = Rig(kind)
        try {
            val total = warmup + files
            val paths = List(total) { index -> "${leafFolder(index / FILES_PER_FOLDER, depth)}/f$index.jpg" }
            // The folders first, as a joiner that reads the tree before its leaves would hold them.
            paths.asSequence()
                .flatMap { ancestorsOf(it).asSequence() }
                .filter { it != "/" }
                .distinct()
                .sortedBy { it.length }
                .forEach { rig.ingestFolder(it, atMillis = 10L) }
            if (walk) rig.ingestUnrelatedTombstone()
            assertEquals(walk, rig.registry.anyTombstoneCouldTarget(File.ID), "the early exit is taken exactly when no tombstone is recorded")

            // Sealed off the clock — sealing is the sender's cost, not the ingest's — and a slice
            // at a time, so a large run does not hold every sealed block on the heap at once.
            fun ingest(range: IntRange): Long {
                var elapsed = 0L
                for (slice in range.chunked(SEAL_SLICE)) {
                    val blocks = slice.map { index -> rig.fileBlock(paths[index], atMillis = 1_000L + index) }
                    val start = System.nanoTime()
                    for (block in blocks) rig.processor.processSyncBlock(block)
                    elapsed += System.nanoTime() - start
                }
                val start = System.nanoTime()
                rig.store.drain()
                return elapsed + (System.nanoTime() - start)
            }
            ingest(0 until warmup)
            System.gc()

            rig.store.reset()
            val elapsed = ingest(warmup until total)
            val reads = rig.store.reads.get()
            val misses = rig.store.misses.get()
            val barriers = rig.store.barriers.get()

            // ⚠ A block that failed to decrypt or parse is dropped without a throw, and a run of
            // dropped blocks would time as a very fast ingest.
            assertNotNull(rig.row(paths[warmup]), "the first timed file landed")
            assertNotNull(rig.row(paths.last()), "the last timed file landed")

            var nanosPerLookup = 0.0
            var nanosPerHash = 0.0
            if (walk) {
                val ancestors = (warmup until total).flatMap { ancestorsOf(paths[it]) }.map { rig.id(it) }
                ancestors.take(warmup).forEach { rig.registry.deletionPointOf(it) }
                val lookupStart = System.nanoTime()
                for (ancestor in ancestors) assertNull(rig.registry.deletionPointOf(ancestor))
                nanosPerLookup = (System.nanoTime() - lookupStart).toDouble() / ancestors.size
                ancestors.take(warmup).forEach { rig.wireId(it) }
                val hashStart = System.nanoTime()
                for (ancestor in ancestors) assertNotNull(rig.wireId(ancestor))
                nanosPerHash = (System.nanoTime() - hashStart).toDouble() / ancestors.size
            }
            return Sample(
                nanosPerBlock = elapsed.toDouble() / files,
                readsPerBlock = reads.toDouble() / files,
                missesPerBlock = misses.toDouble() / files,
                barriersPerBlock = barriers.toDouble() / files,
                nanosPerLookup = nanosPerLookup,
                nanosPerHash = nanosPerHash,
            )
        } finally {
            rig.close()
        }
    }

    /**
     * The deterministic half: per ingested file block, the walk adds two point reads for every
     * ancestor folder below the root, both of which miss, and two nested transactions. The root
     * costs no read: it has no deletion point by rule (`isStructuralFolderId`), so none is looked up.
     *
     * ⚠ An equality, on purpose. A smaller number means the gate got cheaper — say so in
     * `docs/tech-debt.md` ("The container gate now does its walk on almost every device") and
     * re-pin; a larger one means a block's transaction grew.
     */
    @Test
    fun theWalkAddsTwoPointReadsAndTwoNestedTransactionsPerAncestor() {
        val files = 300
        for (depth in DEPTHS) {
            val exit = runOnce(StoreKind.MEMORY, depth, files, warmup = FILES_PER_FOLDER, walk = false)
            val walk = runOnce(StoreKind.MEMORY, depth, files, warmup = FILES_PER_FOLDER, walk = true)
            assertEquals(
                2.0 * depth,
                walk.readsPerBlock - exit.readsPerBlock,
                "depth $depth: point reads the gate adds per file block (exit ${exit.readsPerBlock}, walk ${walk.readsPerBlock})",
            )
            assertEquals(
                2.0 * depth,
                walk.missesPerBlock - exit.missesPerBlock,
                "depth $depth: every read the gate adds is a miss",
            )
            // ⚠ The other half of the price, and the larger one on the JVM SQLite store: the walk
            // asks `anyTombstoneCouldTarget` once per ancestor, the root included, and
            // `deletionPointOf` once per ancestor below the root; each opens a nested
            // `database.transaction`, and every transaction ends by sending the store a commit
            // barrier. That is 2 × depth + 1, less the one `anyTombstoneCouldTarget` the early exit
            // already asks.
            assertEquals(
                2.0 * depth,
                walk.barriersPerBlock - exit.barriersPerBlock,
                "depth $depth: nested transactions the gate adds per file block (exit ${exit.barriersPerBlock}, walk ${walk.barriersPerBlock})",
            )
        }
    }

    @Test
    fun containerGateCost_onALargeIngest() {
        val files = System.getenv("TENSHU_CONTAINER_GATE_BENCH")?.toIntOrNull() ?: return
        val runs = System.getenv("TENSHU_CONTAINER_GATE_BENCH_RUNS")?.toIntOrNull() ?: 5

        println(
            "GATE-BENCH files=$files runs=$runs filesPerFolder=$FILES_PER_FOLDER " +
                "jvm=${System.getProperty("java.version")} os=${System.getProperty("os.name")} " +
                "cpus=${Runtime.getRuntime().availableProcessors()} maxHeapMb=${Runtime.getRuntime().maxMemory() shr 20}",
        )
        println(
            "GATE-BENCH | store | depth | exit µs/block | walk µs/block | delta µs/block | delta % | " +
                "reads/block exit | reads/block walk | reads added | barriers/block exit | barriers/block walk | " +
                "µs/lookup | of which hash | exit range | walk range |",
        )
        for (kind in StoreKind.entries) {
            // One discarded pass of each mode per store, so neither mode is timed on colder code.
            runOnce(kind, DEPTHS.last(), minOf(files, 5_000), WARMUP_BLOCKS, walk = false)
            runOnce(kind, DEPTHS.last(), minOf(files, 5_000), WARMUP_BLOCKS, walk = true)
            for (depth in DEPTHS) {
                val exits = mutableListOf<Sample>()
                val walks = mutableListOf<Sample>()
                // Alternated, so drift (heap growth, thermal, a noisy neighbour) lands on both.
                repeat(runs) {
                    exits += runOnce(kind, depth, files, WARMUP_BLOCKS, walk = false)
                    walks += runOnce(kind, depth, files, WARMUP_BLOCKS, walk = true)
                }
                val exit = median(exits.map { it.nanosPerBlock }) / 1_000
                val walk = median(walks.map { it.nanosPerBlock }) / 1_000
                val addedPerBlock = walks.first().readsPerBlock - exits.first().readsPerBlock
                println(
                    "GATE-BENCH | ${kind.label} | $depth | ${exit.f()} | ${walk.f()} | ${(walk - exit).f()} | " +
                        "${((walk - exit) / exit * 100).f()} | ${exits.first().readsPerBlock.f()} | " +
                        "${walks.first().readsPerBlock.f()} | ${(addedPerBlock * files).toLong()} | " +
                        "${exits.first().barriersPerBlock.f()} | ${walks.first().barriersPerBlock.f()} | " +
                        "${(median(walks.map { it.nanosPerLookup }) / 1_000).f()} | " +
                        "${(median(walks.map { it.nanosPerHash }) / 1_000).f()} | " +
                        "${range(exits)} | ${range(walks)} |",
                )
            }
        }
    }

    private fun median(values: List<Double>): Double = values.sorted().let { sorted ->
        if (sorted.size % 2 == 1) sorted[sorted.size / 2] else (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) / 2
    }

    private fun range(samples: List<Sample>): String =
        "${(samples.minOf { it.nanosPerBlock } / 1_000).f()}–${(samples.maxOf { it.nanosPerBlock } / 1_000).f()}"

    private fun Double.f(): String = String.format("%.2f", this)
}
