@file:OptIn(SharedReplicaPlatformApi::class, kotlinx.cinterop.ExperimentalForeignApi::class)

package org.tenshu.sdk.ios

import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.proxy.db.DatabaseLock
import org.tenshu.core.common.proxy.db.sqlite.ReplicaBuild
import org.tenshu.core.common.proxy.db.sqlite.ReplicaOpenResult
import org.tenshu.core.common.proxy.db.sqlite.SharedReplicaDeletion
import org.tenshu.core.common.proxy.db.sqlite.SharedReplicaPlatformApi
import org.tenshu.core.common.proxy.db.sqlite.SharedReplicaStore
import org.tenshu.core.common.proxy.db.sqlite.SharedReplicaWipeStart
import org.tenshu.core.common.relation.relationReference
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.ContentChangedFileModification
import org.tenshu.core.file.CreatedFileModification
import org.tenshu.core.file.File
import org.tenshu.core.file.FileModification
import org.tenshu.core.file.FileService
import org.tenshu.core.file.Folder
import org.tenshu.file.test.createFileProxy
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSThread
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * A folder's delete cascade over the **real** iOS SQLite store, where every outermost access is one
 * `BEGIN IMMEDIATE` transaction under `HOLD_MAX` (1 s).
 *
 * ⚠⚠ The device case (2026-12-20): right after pairing into a realm whose folder had been deleted,
 * Photos fenced at every launch. Each slice reaped 64 files, and each reaped file deleted its whole
 * history, every history row rewriting the realm-wide `MODIFICATIONS` list: 64 files were ~1 s. A
 * fenced slice rolls back, so the retry fenced the same way, for good. The slice now also stops at a
 * deadline (`DELETE_CASCADE_SLICE_TIME`), and a file's history goes in one batch, one rewrite of
 * each list. The commonTest that pins the bound on a modelled clock is
 * `BigFolderTombstoneSlicesTest` (`:sync-service-proxy`). Every name is made up.
 */
class FolderDeleteCascadeSharedReplicaTest {

    private val build = ReplicaBuild(coreVersion = 22, coreFloor = 22, services = mapOf("example/file" to 1), serviceFloors = mapOf("example/file" to 1))

    /** The slice of `UIApplication` the binding's adapter uses: always foreground, always protected. */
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

    /** The binding an app installs at launch; `open` on it again is the graph's rebuild after a fence. */
    private fun binding(): SharedReplicaBinding {
        val directory = NSTemporaryDirectory() + "foldercascade-" + Random.nextLong().toString(16) + "/replica"
        NSFileManager.defaultManager.createDirectoryAtPath(directory, true, null, null)
        val app = App()
        return SharedReplicaBinding(
            directory = directory,
            appName = "app.example.photos",
            seams = Seams(),
            adapterFactory = { onJobOutcome ->
                SharedReplicaUiKitAdapter(
                    app = app,
                    queue = DispatchReplicaWorkerQueue("org.tenshu.replica.worker.foldercascade-" + Random.nextLong().toString(16)),
                    log = {},
                    onJobOutcome = onJobOutcome,
                )
            },
        ).also { it.installAtLaunch() }
    }

    /** The longest outermost hold of the lock: one SQLite transaction on this store. */
    private class HoldTimer(private val delegate: DatabaseLock) : DatabaseLock {
        private var depth = 0
        private var start: TimeMark? = null
        var longest: Duration = Duration.ZERO
            private set

        override fun <R> withLock(block: () -> R): R = delegate.withLock {
            if (depth++ == 0) start = TimeSource.Monotonic.markNow()
            try {
                block()
            } finally {
                if (--depth == 0) longest = maxOf(longest, start!!.elapsedNow())
            }
        }
    }

    private val folder = "/f"
    private val files = (0 until FILES).map { "$folder/p$it.jpg" }

    private fun proxyOver(store: SharedReplicaStore, timer: HoldTimer) = createFileProxy(objectStore = store, lock = timer)

    private fun id(proxy: org.tenshu.core.common.TestProxy, path: String): DataId =
        DataId.StringDataId.create(context = proxy.tContext, type = File.ID, keyValue = path)

    /**
     * [FILES] files in [folder], each with [HISTORY] history rows, and a realm-wide `MODIFICATIONS`
     * of [OTHER_MODIFICATIONS] more, as a photo library has. Written in transactions small enough to stay under `HOLD_MAX`.
     */
    private fun seed(store: SharedReplicaStore) {
        val proxy = proxyOver(store, HoldTimer(store.databaseLock))
        val ctx = proxy.sessionContext
        ctx.saveData(Folder.create(ctx.context, folder, files = emptyList()), WriteOrigin.SYNC_INGEST)
        // ⚠ One file a transaction: on a debug simulator a saved history row is a few ms, so 20 files
        // with their histories in one transaction were already past `HOLD_MAX`.
        files.chunked(1).forEach { chunk ->
            ctx.database.transaction {
                chunk.forEach { path ->
                    ctx.saveData(File.create(ctx.context, path), WriteOrigin.SYNC_INGEST)
                    ctx.saveData(CreatedFileModification.create(ctx.context, path, timestamp = 1, deviceId = "d"), WriteOrigin.SYNC_INGEST)
                    (2..HISTORY).forEach { at ->
                        ctx.saveData(
                            ContentChangedFileModification.create(ctx.context, path, timestamp = at.toLong(), deviceId = "d", manifestId = "m$at"),
                            WriteOrigin.SYNC_INGEST,
                        )
                    }
                }
            }
        }
        val log = ctx.relationReference(FileService.Relations.MODIFICATIONS)
        (0 until OTHER_MODIFICATIONS).chunked(500).forEach { chunk ->
            ctx.database.addAllToArray(
                log,
                chunk.map { CreatedFileModification.create(ctx.context, "/elsewhere/e$it.jpg", timestamp = 1, deviceId = "d") },
            )
        }
        assertNull(store.fencedBy, "precondition: seeding stayed under HOLD_MAX")
    }

    @Test
    fun aFolderOfFilesWithHistoriesDrainsUnderHoldMax_andAfterAFenceTheRebuiltGraphDrainsIt() {
        val binding = binding() // on the test's thread: `installAtLaunch` is main-only
        val first = binding.open(build)
        seed(first)

        // No deadline: the whole folder in one slice. ⚠ Not the 64-row bound any more: since a file's
        // history goes in one batch, 64 files only just reach HOLD_MAX on a debug simulator.
        val before = HoldTimer(first.databaseLock)
        val old = proxyOver(first, before)
        val started = TimeSource.Monotonic.markNow()
        runCatching {
            old.sessionContext.drainDeleteCascade(id(old, folder), WriteOrigin.SYNC_INGEST, sliceRows = FILES, sliceTime = Duration.INFINITE)
        }
        println("[folder-cascade] no deadline, one slice: longest hold ${before.longest}, fenced=${first.fencedBy}, after ${started.elapsedNow()}")
        assertNotNull(first.fencedBy, "$FILES files in one slice must exceed HOLD_MAX here; if not, raise FILES or OTHER_MODIFICATIONS")

        // The graph is rebuilt over a fresh handle, as the app does after the cover.
        val second = binding.open(build)
        val timer = HoldTimer(second.databaseLock)
        val proxy = proxyOver(second, timer)
        assertNotNull(proxy.database.getData(id(proxy, files.first())), "the fenced slice was rolled back")
        val drained = TimeSource.Monotonic.markNow()
        proxy.sessionContext.drainDeleteCascade(id(proxy, folder), WriteOrigin.SYNC_INGEST)
        proxy.sessionContext.deleteData(id(proxy, folder), WriteOrigin.SYNC_INGEST)
        println("[folder-cascade] with the deadline: longest hold ${timer.longest}, $FILES files in ${drained.elapsedNow()}")

        // The store's own watchdog is the measure: a hold past HOLD_MAX fences the handle.
        assertNull(second.fencedBy, "no slice held the write lock past HOLD_MAX")
        assertNull(proxy.database.getData(id(proxy, folder)), "the folder is deleted")
        files.forEach { assertNull(proxy.database.getData(id(proxy, it)), "$it is reaped") }
    }

    /** Two files at [FileModification.RETENTION_CAP] beside [OTHER_MODIFICATIONS] others, one file a transaction. */
    private fun seedCapped(store: SharedReplicaStore) {
        val proxy = proxyOver(store, HoldTimer(store.databaseLock))
        val ctx = proxy.sessionContext
        listOf(CAPPED_OLD_WAY, CAPPED).forEach { path ->
            ctx.database.transaction {
                ctx.saveData(File.create(ctx.context, path), WriteOrigin.SYNC_INGEST)
                ctx.saveData(CreatedFileModification.create(ctx.context, path, timestamp = 1, deviceId = "d"), WriteOrigin.SYNC_INGEST)
                (2..FileModification.RETENTION_CAP).forEach { at ->
                    ctx.saveData(
                        ContentChangedFileModification.create(ctx.context, path, timestamp = at.toLong(), deviceId = "d", manifestId = "m$at"),
                        WriteOrigin.SYNC_INGEST,
                    )
                }
            }
        }
        val log = ctx.relationReference(FileService.Relations.MODIFICATIONS)
        (0 until OTHER_MODIFICATIONS).chunked(500).forEach { chunk ->
            ctx.database.addAllToArray(
                log,
                chunk.map { CreatedFileModification.create(ctx.context, "/elsewhere/e$it.jpg", timestamp = 1, deviceId = "d") },
            )
        }
        assertNull(store.fencedBy, "precondition: seeding stayed under HOLD_MAX")
    }

    /**
     * ⚠⚠ A slice's deadline is checked between files, so one file's delete must fit in a hold by
     * itself. A file at the history cap used to delete its 50 history rows one by one, each rewriting
     * the realm-wide `MODIFICATIONS` list: about 1 s on a debug simulator. The cascade is now one batch
     * with one rewrite per array. The control deletes the other file's rows the old way, row by row.
     */
    @Test
    fun aFileAtTheHistoryCapDeletesWellUnderHoldMax() {
        val binding = binding()
        val first = binding.open(build)
        seedCapped(first)

        val oldWay = HoldTimer(first.databaseLock)
        val old = proxyOver(first, oldWay)
        val rows = old.sessionContext.database.getArrayData(
            old.sessionContext.relationReference(FileService.Relations.MODIFICATIONS),
        )?.toList().orEmpty().mapNotNull { row ->
            val composite = row as? org.tenshu.core.Composite ?: return@mapNotNull null
            if (composite.getField<org.tenshu.core.TString>(FileModification.Field.FILE_ID).get() != CAPPED_OLD_WAY) return@mapNotNull null
            DataId.StringDataId.create(
                context = old.tContext,
                type = FileModification.ID,
                keyValue = composite.getField<org.tenshu.core.TString>(FileModification.Field.COMPOSITE_KEY).get(),
            )
        }
        assertEquals(FileModification.RETENTION_CAP, rows.size, "precondition: the control file is at the cap")
        runCatching {
            old.sessionContext.database.transaction {
                rows.forEach { old.sessionContext.deleteData(it, WriteOrigin.SYNC_INGEST) }
            }
        }
        println("[history-cap] row by row: ${rows.size} rows, hold ${oldWay.longest}, fenced=${first.fencedBy}")

        // A fresh handle, whether or not the control fenced, as the app rebuilds its graph.
        val second = binding.open(build)
        val timer = HoldTimer(second.databaseLock)
        val proxy = proxyOver(second, timer)
        proxy.sessionContext.deleteData(id(proxy, CAPPED), WriteOrigin.SYNC_INGEST)
        println("[history-cap] one batch: hold ${timer.longest}")

        assertNull(second.fencedBy, "the delete held the write lock under HOLD_MAX")
        assertNull(proxy.database.getData(id(proxy, CAPPED)), "the file is deleted")
        assertTrue(
            timer.longest < HOLD_MAX / 4,
            "one file at the cap must leave a slice room under HOLD_MAX; it held ${timer.longest}",
        )
    }

    private companion object {
        const val FILES = 200
        const val HISTORY = 10
        const val OTHER_MODIFICATIONS = 5_000
        const val CAPPED = "/capped.jpg"
        const val CAPPED_OLD_WAY = "/capped-old-way.jpg"

        /** The shared replica's write-transaction cap. */
        val HOLD_MAX = 1.seconds
    }
}
