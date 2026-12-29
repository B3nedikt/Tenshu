package org.tenshu.file.proxy

import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.proxy.ExternalPropertyWriter
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.OnDemandResolution
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.Data
import org.tenshu.core.file.File
import org.tenshu.core.file.sync.FileSyncPreferences
import org.tenshu.core.file.sync.PathSyncOverride
import org.tenshu.core.file.sync.SyncPolicy
import org.tenshu.core.file.system.OfflineKeeper
import org.tenshu.core.file.system.ReplaceFile
import org.tenshu.core.file.system.UploadFile
import org.tenshu.core.toTByteArray
import org.tenshu.core.toTString
import org.tenshu.core.collection.list.TList
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.file.ContentId as FileContentIdProperty
import org.tenshu.core.schema.propertyRef
import org.tenshu.file.impl.OfflineKeeperImplementation
import org.tenshu.file.test.createFileProxy
import org.tenshu.preference.DeviceSetting
import org.tenshu.preference.Preference
import org.tenshu.sync.common.ContentResolvability
import org.tenshu.sync.common.FileContentSyncEmitter
import org.tenshu.sync.common.SyncBlockEmitterHolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The offline keeper's **evict half** end to end (`retention-quota-model.md`
 * Face B): the wiring from the device's stored ceiling, through the tree walk, to
 * bytes actually leaving the `FileDatabase`.
 *
 * `LocalCacheEvictionTest` covers the *decision*; this covers the parts a pure
 * function cannot — that the preference is read at all, and that eviction drops
 * bytes without touching the entity. A silently-misread preference would disable
 * the whole feature while every unit test stayed green.
 */
class OfflineKeeperEvictionTest {

    private val deviceId = "test-device"

    @Test
    fun `evicts the coldest file once the ceiling is exceeded`() = runTest {
        val proxy = createFileProxy(backgroundScope, deviceId = deviceId)

        // 4 bytes each; written oldest-first, and InMemoryFileDatabase stamps
        // write order, so /cold.bin is the coldest.
        proxy.upload("cold.bin")
        proxy.upload("warm.bin")
        proxy.writeSetting(FileSyncPreferences.MaxLocalBytes, 6L)

        proxy.runKeeper()

        assertNull(
            proxy.fileDatabase.fileSize("/cold.bin"),
            "8 bytes held against a 6-byte ceiling ⇒ the coldest file's bytes go",
        )
        assertNotNull(
            proxy.fileDatabase.fileSize("/warm.bin"),
            "the sweep must stop once under the ceiling, not flush the cache",
        )
        assertNotNull(
            proxy.database.getData(proxy.fileId("/cold.bin")),
            "eviction is not a delete — the File entity and its metadata survive",
        )
    }

    @Test
    fun `evicts nothing under the shipped defaults`() = runTest {
        val proxy = createFileProxy(backgroundScope, deviceId = deviceId)
        proxy.upload("a.bin")
        proxy.upload("b.bin")

        // No settings written at all: the ceiling defaults to 0 (unlimited) and
        // InMemoryFileDatabase reports no free-space figure, so the floor is
        // skipped. ⚠ This guards against a default that starts
        // deleting people's cached content the first time the keeper runs.
        proxy.runKeeper()

        assertNotNull(proxy.fileDatabase.fileSize("/a.bin"))
        assertNotNull(proxy.fileDatabase.fileSize("/b.bin"))
    }

    /** ⚠⚠ The only copy of an edit whose write was cut off: neither a row nor the journal knows of it. */
    @Test
    fun `spares what a write that was cut off left`() = runTest {
        val proxy = createFileProxy(
            backgroundScope,
            deviceId = deviceId,
            syncBlockEmitterHolder = SyncBlockEmitterHolder().apply { fileContentEmitter = QueuedContentEmitter() },
        )
        proxy.upload("cut-off.bin")
        proxy.upload("sent.bin")
        LocalFileWrites.Write(proxy.fileDatabase, "/cut-off.bin").begins()
        proxy.fileDatabase.writeRawByteArray("/cut-off.bin", byteArrayOf(9, 9, 9, 9, 9))
        proxy.writeSetting(FileSyncPreferences.MaxLocalBytes, 2L)

        proxy.runKeeper()

        assertNotNull(proxy.fileDatabase.fileSize("/cut-off.bin"))
        assertNull(proxy.fileDatabase.fileSize("/sent.bin"))
    }

    /**
     * ⚠⚠ The row names another device's content, because this device's edit lost against it, so the journal asked
     * through the row knows nothing. The edit's bytes are still owed: the other device makes its conflict copy from them.
     */
    @Test
    fun `spares a version that lost and has not reached the relay`() = runTest {
        val emitter = QueuedContentEmitter()
        val proxy = createFileProxy(
            backgroundScope,
            deviceId = deviceId,
            syncBlockEmitterHolder = SyncBlockEmitterHolder().apply { fileContentEmitter = emitter },
        )
        proxy.upload("lost.bin")
        proxy.upload("sent.bin")
        emitter.queuedAt += "/lost.bin"
        proxy.writeSetting(FileSyncPreferences.MaxLocalBytes, 2L)

        proxy.runKeeper()

        assertNotNull(proxy.fileDatabase.fileSize("/lost.bin"))
        assertNull(proxy.fileDatabase.fileSize("/sent.bin"), "sanity: the sweep ran")
    }

    /** ⚠⚠ On a Mac an upload of "/Report.bin" writes into the "/report.bin" that is there, and is queued under its own name. */
    @Test
    fun `spares bytes an upload is queued for under another spelling of the file`() = runTest {
        val emitter = QueuedContentEmitter()
        val proxy = createFileProxy(
            backgroundScope,
            deviceId = deviceId,
            syncBlockEmitterHolder = SyncBlockEmitterHolder().apply { fileContentEmitter = emitter },
        )
        proxy.upload("report.bin")
        proxy.upload("sent.bin")
        emitter.queuedAt += "/Report.bin"
        emitter.sameFileAsQueued += "/report.bin"
        proxy.writeSetting(FileSyncPreferences.MaxLocalBytes, 2L)

        proxy.runKeeper()

        assertNotNull(proxy.fileDatabase.fileSize("/report.bin"))
        assertNull(proxy.fileDatabase.fileSize("/sent.bin"), "sanity: the sweep ran")
    }

    /**
     * ⚠⚠ Bytes still owed to the relay are not cache (`retention-quota-model.md` §2), and evicting
     * them loses the only copy — the journalled emit would name a `filePath` that no longer exists, leaving the
     * `File` row pointing at content that is nowhere.
     *
     * The unsent file is uploaded **first**, so it is also the coldest and coldest-first ordering
     * alone would take it. Only the journal probe can save it — the same construction the pinned
     * test uses, and what makes this fail rather than pass vacuously when the guard is deleted.
     */
    @Test
    fun `spares a file whose bytes have not reached the relay`() = runTest {
        val emitter = QueuedContentEmitter()
        val proxy = createFileProxy(
            backgroundScope,
            deviceId = deviceId,
            syncBlockEmitterHolder = SyncBlockEmitterHolder().apply { fileContentEmitter = emitter },
        )
        proxy.upload("unsent.bin")
        proxy.upload("sent.bin")
        emitter.queuedFor += "/unsent.bin" to File.Data.id
        // ⚠ 2 bytes, not 6: the unsent file is excluded from the candidate set, so the cache this
        // ceiling measures is /sent.bin alone. A 6-byte ceiling would already be satisfied.
        proxy.writeSetting(FileSyncPreferences.MaxLocalBytes, 2L)

        proxy.runKeeper()

        assertNotNull(
            proxy.fileDatabase.fileSize("/unsent.bin"),
            "bytes the relay has never seen are not cache, even as the coldest thing on disk",
        )
        assertNull(
            proxy.fileDatabase.fileSize("/sent.bin"),
            "the ceiling is still enforced — it is spent on content the relay already holds",
        )
    }

    /**
     * ⚠⚠ The guard asks whether a journal **entry exists**, never whether it weighs anything.
     * `queuedContentBytesFor` is a quota figure and answers `0` for a live intent whose file is
     * empty or whose path no longer sizes — so a `> 0L` guard would read "still owed" as "safely
     * sent" and delete exactly the row it exists to spare.
     */
    @Test
    fun `spares an unsent file the queued-bytes figure reports as weightless`() = runTest {
        val emitter = QueuedContentEmitter()
        val proxy = createFileProxy(
            backgroundScope,
            deviceId = deviceId,
            syncBlockEmitterHolder = SyncBlockEmitterHolder().apply { fileContentEmitter = emitter },
        )
        proxy.upload("weightless.bin")
        proxy.upload("sent.bin")
        emitter.queuedFor += "/weightless.bin" to File.Data.id
        emitter.weighNothing = true
        proxy.writeSetting(FileSyncPreferences.MaxLocalBytes, 2L)

        proxy.runKeeper()

        assertNotNull(
            proxy.fileDatabase.fileSize("/weightless.bin"),
            "a journalled intent that measures 0 is still an intent",
        )
        assertNull(proxy.fileDatabase.fileSize("/sent.bin"), "and the sweep still ran")
    }

    @Test
    fun `spends the unpinned file and spares the pinned one`() = runTest {
        val proxy = createFileProxy(backgroundScope, deviceId = deviceId)

        // The PINNED file is written first, so it is also the COLDEST — coldest-first
        // ordering alone would take it. Only the pin can save it, which is what makes
        // this a real assertion rather than one a no-op sweep would also satisfy.
        proxy.upload("pinned.bin")
        proxy.upload("loose.bin")
        proxy.writeSetting(
            FileSyncPreferences.Overrides,
            listOf(PathSyncOverride("/pinned.bin", SyncPolicy.KEEP_OFFLINE)),
        )
        // ⚠ 2 bytes, not 6: the ceiling measures the *cache* (the 4-byte
        // /loose.bin) and ignores the pin entirely, so a 6-byte ceiling would be
        // satisfied already and nothing would happen.
        proxy.writeSetting(FileSyncPreferences.MaxLocalBytes, 2L)

        proxy.runKeeper()

        assertNotNull(
            proxy.fileDatabase.fileSize("/pinned.bin"),
            "KEEP_OFFLINE is exempt even when it is the coldest thing on disk",
        )
        assertNull(
            proxy.fileDatabase.fileSize("/loose.bin"),
            "the ceiling is still enforced — it is spent on evictable content",
        )
    }

    /**
     * ⚠⚠ A hub keeps everything and evicts nothing, so a realm larger than its disk would fill it, and its database and
     * command journal are on that disk too.
     */
    @Test
    fun `a device that keeps everything fetches only what leaves the floor free`() = runTest {
        val resolver = FetchingResolver()
        val proxy = createFileProxy(backgroundScope, deviceId = deviceId, onDemandResolution = resolver)
        for ((name, size) in listOf("a.bin" to 4, "big.bin" to 40, "c.bin" to 4, "d.bin" to 4)) {
            proxy.upload(name, ByteArray(size))
            proxy.fileDatabase.deleteFile("/$name")
        }
        proxy.writeSetting(FileSyncPreferences.DefaultPolicy, SyncPolicy.KEEP_OFFLINE)
        proxy.writeSetting(FileSyncPreferences.MinFreeSpaceBytes, 2L)
        val disk = proxy.onADiskOf(10L, resolver)

        proxy.runKeeper()

        assertEquals(2, resolver.asked.size, "two of 4 bytes leave 2 of 10 free: ${resolver.asked}")
        assertFalse("/big.bin" in resolver.asked, "not asked of the relay either, or every pass would pull it in vain")
        assertEquals(2L, disk.availableSpaceBytes())

        proxy.runKeeper()
        assertEquals(2, resolver.asked.size, "and the next pass starts nothing new")
    }

    /** ⚠ A disk full of cache must not keep a pin out, not even one larger than what is free before the cache is dropped. */
    @Test
    fun `cache is dropped before a pinned file is fetched, and only as much as it needs`() = runTest {
        val resolver = FetchingResolver()
        val proxy = createFileProxy(backgroundScope, deviceId = deviceId, onDemandResolution = resolver)
        // Oldest first: the 40 are dropped, the 4 stay.
        proxy.upload("a.bin", ByteArray(40))
        proxy.upload("loose.bin")
        proxy.upload("big.bin", ByteArray(40))
        proxy.fileDatabase.deleteFile("/big.bin")
        proxy.pin("/big.bin")
        proxy.writeSetting(FileSyncPreferences.MinFreeSpaceBytes, 3L)
        val disk = proxy.onADiskOf(47L, resolver)

        proxy.runKeeper()

        assertEquals(40L, disk.fileSize("/big.bin"))
        assertNull(disk.fileSize("/a.bin"))
        assertNotNull(disk.fileSize("/loose.bin"))
        assertEquals(3L, resolver.leastFree, "the floor holds while the pass runs, not only after it")
    }

    @Test
    fun `a device that cannot reach the relay drops no cache for a download`() = runTest {
        val resolver = FetchingResolver()
        val proxy = createFileProxy(backgroundScope, deviceId = deviceId, onDemandResolution = resolver)
        proxy.upload("loose.bin")
        proxy.upload("pinned.bin")
        proxy.fileDatabase.deleteFile("/pinned.bin")
        proxy.pin("/pinned.bin")
        proxy.writeSetting(FileSyncPreferences.MinFreeSpaceBytes, 3L)
        proxy.onADiskOf(8L, resolver, isOffline = { true })

        proxy.runKeeper()

        assertNotNull(proxy.fileDatabase.fileSize("/loose.bin"))
    }

    /** ⚠⚠ The next fetch of a path deletes what an interrupted one left. Counted as used, it keeps its own file out for good. */
    @Test
    fun `an interrupted download does not block its own file`() = runTest {
        val resolver = FetchingResolver()
        val proxy = createFileProxy(backgroundScope, deviceId = deviceId, onDemandResolution = resolver)
        proxy.upload("big.bin", ByteArray(40))
        proxy.fileDatabase.deleteFile("/big.bin")
        proxy.pin("/big.bin")
        proxy.writeSetting(FileSyncPreferences.MinFreeSpaceBytes, 2L)
        proxy.fileDatabase.writeRawByteArray("/big.bin" + ExternalPropertyWriter.PARTIAL_SUFFIX, ByteArray(30))
        val disk = proxy.onADiskOf(50L, resolver)

        proxy.runKeeper()

        assertEquals(40L, disk.fileSize("/big.bin"))
    }

    /** ⚠⚠ Two fetches of one file at once can put a damaged copy in its place, and a hub starts two passes when it starts. */
    @Test
    fun `two passes at once fetch each file once`() = runTest {
        val resolver = FetchingResolver(takesMs = 1_000)
        val proxy = createFileProxy(this, deviceId = deviceId, onDemandResolution = resolver)
        for (name in listOf("a.bin", "c.bin")) {
            proxy.upload(name)
            proxy.fileDatabase.deleteFile("/$name")
        }
        proxy.writeSetting(FileSyncPreferences.DefaultPolicy, SyncPolicy.KEEP_OFFLINE)
        proxy.writeSetting(FileSyncPreferences.MinFreeSpaceBytes, 3L)
        proxy.onADiskOf(1_000L, resolver)

        joinAll(launch { proxy.runKeeper() }, launch { proxy.runKeeper() })

        assertEquals(listOf("/a.bin", "/c.bin"), resolver.asked.sorted())
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a pinned file is fetched when evicting cache makes up the floor`() = runTest {
        val resolver = FetchingResolver()
        val proxy = createFileProxy(backgroundScope, deviceId = deviceId, onDemandResolution = resolver)
        proxy.upload("loose.bin")
        proxy.upload("pinned.bin")
        proxy.fileDatabase.deleteFile("/pinned.bin")
        proxy.writeSetting(
            FileSyncPreferences.Overrides,
            listOf(PathSyncOverride("/pinned.bin", SyncPolicy.KEEP_OFFLINE)),
        )
        proxy.writeSetting(FileSyncPreferences.MinFreeSpaceBytes, 3L)
        proxy.onADiskOf(8L, resolver)

        proxy.runKeeper()

        assertNotNull(proxy.fileDatabase.fileSize("/pinned.bin"))
        assertNull(proxy.fileDatabase.fileSize("/loose.bin"), "and the floor holds again after the pass")
    }

    /** ⚠⚠ A hub whose notes cannot be written, on a full disk for one, must still fetch what it lacks and evict. */
    @Test
    fun `a check for replaced copies that fails does not stop the pass`() = runTest {
        val resolver = FetchingResolver()
        val proxy = createFileProxy(backgroundScope, deviceId = deviceId, onDemandResolution = resolver)
        proxy.upload("a.bin")
        proxy.upload("pinned.bin")
        proxy.fileDatabase.deleteFile("/pinned.bin")
        proxy.pin("/pinned.bin")
        val files = proxy.fileDatabase
        resolver.disk = object : FileDatabase by files {
            override fun availableSpaceBytes(): Long = Long.MAX_VALUE / 4
        }
        var failed = false
        val broken = object : FileDatabase by resolver.disk {
            override fun writeRawByteArray(filePath: String, bytes: ByteArray) {
                failed = true
                error("No space left on device")
            }
        }
        proxy.additionalImplementations[OfflineKeeper.ID] = OfflineKeeperImplementation(
            fileDatabase = broken,
            deviceId = deviceId,
            syncBlockEmitterHolder = SyncBlockEmitterHolder(),
        )

        proxy.runKeeper()

        assertEquals(true, failed)
        assertEquals(listOf("/pinned.bin"), resolver.asked)
    }

    /** ⚠⚠ A hub shows the date of its last complete pass. One that moves while nothing can be fetched hides a dead backup. */
    @Test
    fun `a pass counts as complete only when everything that is kept offline is here`() = runTest {
        val resolver = FetchingResolver()
        val proxy = createFileProxy(backgroundScope, deviceId = deviceId, onDemandResolution = resolver)
        proxy.upload("a.bin")
        proxy.upload("pinned.bin")
        proxy.fileDatabase.deleteFile("/pinned.bin")
        proxy.pin("/pinned.bin")
        val report = OfflineKeeperReport()
        var offline = false
        var metered = false
        var relayHas = ContentResolvability.RESOLVABLE
        val queued = mutableSetOf<String>()
        val holder = SyncBlockEmitterHolder()
        holder.fileContentEmitter = object : FileContentSyncEmitter {
            override suspend fun hasQueuedContentAt(filePath: String): Boolean = filePath in queued
            override suspend fun contentResolvability(targetEntityId: DataId, contentId: String) = relayHas
            override suspend fun emitFileContent(targetEntityId: DataId, propertyId: String, filePath: String) = true
            override suspend fun shareContentToRealm(contentId: String, targetRealmOwnerId: String, targetPropertyId: String) = true
        }
        suspend fun isComplete(capacity: Long = Long.MAX_VALUE / 4): Boolean {
            proxy.onADiskOf(capacity, resolver, { offline }, holder, { metered }, report)
            val before = report.started
            proxy.runKeeper()
            return report.complete > before
        }

        proxy.writeSetting(FileSyncPreferences.MinFreeSpaceBytes, 4L)
        assertEquals(false, isComplete(capacity = 4L), "no room")
        resolver.fails = true
        assertEquals(false, isComplete(), "the relay has it and it could not be fetched")
        relayHas = ContentResolvability.UNKNOWN
        assertEquals(false, isComplete(), "nobody knows")
        relayHas = ContentResolvability.ABSENT
        assertEquals(true, isComplete(), "its device has yet to send it")
        relayHas = ContentResolvability.RESOLVABLE
        resolver.fails = false
        metered = true
        assertEquals(false, isComplete(), "it waits for Wi-Fi")
        metered = false
        assertEquals(true, isComplete())
        offline = true
        assertEquals(false, isComplete(), "what is there to fetch is not known")
        offline = false

        // Another device replaced it, and only the old copy is here.
        val old = proxy.fileDatabase.readBytes("/pinned.bin")!!.get()
        proxy.sessionContext.executeAsync<Data>(
            operationId = ReplaceFile.ID,
            caller = null,
            params = mapOf(
                ReplaceFile.Params.PARENT_PATH to "/".toTString(),
                ReplaceFile.Params.FILE_NAME to "pinned.bin".toTString(),
                ReplaceFile.Params.DATA to byteArrayOf(9, 9, 9, 9, 9, 9).toTByteArray(proxy.tContext),
            ),
        )
        proxy.fileDatabase.writeRawByteArray("/pinned.bin", old)
        ReplacedCopies(proxy.sessionContext, proxy.fileDatabase, holder, { deviceId }).record("/pinned.bin")
        resolver.fails = true
        assertEquals(false, isComplete(), "the old version is no backup of the new one")
        queued += "/pinned.bin"
        assertEquals(false, isComplete(), "nor is a copy that nobody can say the version of")
    }

    /** Puts the keeper and its downloads on a disk of [capacity] bytes. */
    private fun TestProxy.onADiskOf(
        capacity: Long,
        resolver: FetchingResolver,
        isOffline: (() -> Boolean)? = null,
        holder: SyncBlockEmitterHolder? = null,
        metered: MeteredNetworkSignal = MeteredNetworkSignal.Unknown,
        report: OfflineKeeperReport? = null,
    ): FileDatabase {
        val files = fileDatabase
        val paths = listOf("/a.bin", "/big.bin", "/c.bin", "/d.bin", "/loose.bin", "/pinned.bin")
            .flatMap { listOf(it, it + ExternalPropertyWriter.PARTIAL_SUFFIX) }
        val disk = object : FileDatabase by files {
            override fun availableSpaceBytes(): Long = capacity - paths.sumOf { files.fileSize(it) ?: 0L }
        }
        resolver.disk = disk
        additionalImplementations[OfflineKeeper.ID] =
            OfflineKeeperImplementation(disk, deviceId, holder, metered, isOffline, report)
        return disk
    }

    private fun TestProxy.pin(path: String) =
        writeSetting(FileSyncPreferences.Overrides, listOf(PathSyncOverride(path, SyncPolicy.KEEP_OFFLINE)))

    /** Lands a file's bytes the way a fetch does: on the disk, under its path. */
    private class FetchingResolver(private val takesMs: Long = 0L) : OnDemandResolution {
        lateinit var disk: FileDatabase
        val asked = mutableListOf<String>()
        var leastFree = Long.MAX_VALUE
        var fails = false

        override suspend fun resolve(
            sessionContext: SessionContext,
            entityId: DataId,
            propertyId: String,
            params: TList<Data>?,
        ): TResult<Data?> {
            val path = (entityId as DataId.StringDataId).keyValue.get()
            asked += path
            delay(takesMs)
            // As the real one, which does not say that there was nothing.
            if (fails) return TResult.Success.create(sessionContext.context, null)
            disk.deleteFile(path + ExternalPropertyWriter.PARTIAL_SUFFIX)
            disk.writeRawByteArray(path, if (path == "/big.bin") ByteArray(40) else byteArrayOf(1, 2, 3, 4))
            leastFree = minOf(leastFree, disk.availableSpaceBytes()!!)
            return TResult.Success.create(sessionContext.context, null)
        }
    }

    private suspend fun TestProxy.upload(name: String, bytes: ByteArray = byteArrayOf(1, 2, 3, 4)) {
        sessionContext.executeAsync<Data>(
            operationId = UploadFile.ID,
            caller = null,
            params = mapOf(
                UploadFile.Params.PARENT_PATH to "/".toTString(),
                UploadFile.Params.FILE_NAME to name.toTString(),
                UploadFile.Params.DATA to bytes.toTByteArray(tContext),
            ),
        )
    }

    private suspend fun TestProxy.runKeeper() {
        sessionContext.executeAsync<Data>(
            operationId = OfflineKeeper.ID,
            caller = null,
            params = null,
        )
    }

    private fun <T> TestProxy.writeSetting(
        preference: Preference<T>,
        value: T,
    ) {
        sessionContext.saveData(
            Entity.create<DeviceSetting>(
                context = tContext,
                composite = DeviceSetting.create(
                    context = tContext,
                    deviceId = deviceId,
                    preferenceId = preference.id,
                    value = preference.adapter.toData(value, tContext),
                ),
            ),
        )
    }

    private fun TestProxy.fileId(path: String): DataId =
        DataId.StringDataId.create(context = tContext, type = File.ID, keyValue = path)

    /**
     * Reports the given `(file path, property)` pairs as still journalled for the relay.
     *
     * [weighNothing] models the two real cases where [queuedContentBytesFor] answers `0` for a live
     * entry — an empty file, and a `filePath` the database can no longer size — while
     * [hasQueuedContentFor] still answers `true`. The keeper must follow the second.
     */
    private class QueuedContentEmitter : FileContentSyncEmitter {
        val queuedFor = mutableSetOf<Pair<String, String>>()

        /** Paths whose bytes are owed, whatever their row names. */
        val queuedAt = mutableSetOf<String>()

        override suspend fun queuedContentPaths(): Set<String> = queuedAt

        /** Paths the disk takes for the file of a queued one, under another spelling. */
        val sameFileAsQueued = mutableSetOf<String>()

        override suspend fun hasQueuedContentAt(filePath: String): Boolean = filePath in queuedAt || filePath in sameFileAsQueued
        var weighNothing = false

        private fun isQueued(targetEntityId: DataId, propertyId: String): Boolean =
            (targetEntityId as DataId.StringDataId).keyValue.get() to propertyId in queuedFor

        override suspend fun emitFileContent(targetEntityId: DataId, propertyId: String, filePath: String): Boolean = true

        override suspend fun shareContentToRealm(contentId: String, targetRealmOwnerId: String, targetPropertyId: String): Boolean = true

        override suspend fun queuedContentBytesFor(targetEntityId: DataId, propertyId: String): Long =
            if (!weighNothing && isQueued(targetEntityId, propertyId)) 1_024L else 0L

        override suspend fun hasQueuedContentFor(targetEntityId: DataId, propertyId: String): Boolean =
            isQueued(targetEntityId, propertyId)
    }

    private fun TestProxy.contentIdOf(path: String): String {
        val row = sessionContext.database.getData(
            DataId.StringDataId.create(context = tContext, type = File.ID, keyValue = path)
        )!!
        return (sessionContext.resolveProperty(
            row,
            propertyRef(File.FileContentIdProperty.id),
        ) as TString).get()
    }
}
