package org.tenshu.file.impl

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.tenshu.core.Data
import org.tenshu.core.number.TInteger
import org.tenshu.core.TString
import org.tenshu.core.TResult
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.ExternalPropertyWriter
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.onDemandResolution
import org.tenshu.core.common.util.bestEffort
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.optionalFieldValue
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.Data
import org.tenshu.core.file.File
import org.tenshu.core.file.Folder
import org.tenshu.core.file.Size
import org.tenshu.core.file.sync.FileSyncPreferences
import org.tenshu.core.file.sync.SyncPolicy
import org.tenshu.core.file.sync.SyncRuleSet
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.system.hasDotSegment
import org.tenshu.core.schema.isSubtypeOf
import org.tenshu.core.schema.propertyRef
import org.tenshu.core.time.clock
import org.tenshu.file.proxy.FileBytesPropertyWriter
import org.tenshu.file.proxy.LocalFileWrites
import org.tenshu.file.proxy.OfflineKeeperReport
import org.tenshu.file.proxy.ReplacedCopies
import org.tenshu.file.proxy.ThumbnailCacheSidecars
import org.tenshu.file.proxy.ThumbnailClasses
import org.tenshu.sync.common.spellingFreeKey
import org.tenshu.sync.common.ContentResolvability
import org.tenshu.sync.common.SyncBlockEmitterHolder
import org.tenshu.file.proxy.readFileSyncRuleSet
import org.tenshu.file.proxy.readLongDeviceSetting

/**
 * The keeper's pure download-selection decision, split out so it's unit-testable
 * without a proxy: the paths whose effective policy is [SyncPolicy.KEEP_OFFLINE]
 * but whose bytes are **absent** locally. [files] is `(path, hasLocalBytes)`.
 */
internal fun selectKeepOfflineDownloads(
    ruleSet: SyncRuleSet,
    files: List<Pair<String, Boolean>>,
    /**
     * ⚠⚠ The download half's network rule (`control-background-work-off-fgs.md` §5.6). Kept-offline
     * content is fetched on an unmetered network only, so a metered one selects nothing. The rule
     * lives here, not as the schedule's `NETWORK_UNMETERED` constraint, which would hold back the
     * eviction half too: on Android WorkManager is the item's only driver, and a mostly-cellular
     * device would never evict. The schedule asks for no network.
     */
    metered: Boolean = false,
): List<String> = if (metered) emptyList() else files
    .filter { (path, hasLocalBytes) ->
        !hasLocalBytes && ruleSet.effectivePolicy(path) == SyncPolicy.KEEP_OFFLINE
    }
    .map { it.first }

/**
 * The offline keeper's proxy-side reconcile (`OfflineKeeper`,
 * `drive-offline-online.md` §3.2 background half). **Two halves, one tree walk:**
 *
 *  1. **Download** — every file whose effective policy is [SyncPolicy.KEEP_OFFLINE]
 *     but whose bytes are absent locally gets its OnDemand fetch driven, as long as the
 *     free-disk floor holds. Cache is dropped first where that makes the room.
 *  2. **Evict** — content over the device's local-cache ceiling or under its
 *     free-disk floor is dropped coldest-first (`retention-quota-model.md` Face B,
 *     `drive-offline-online.md` §4.4).
 *  3. **Evict thumbnails** — the same decision over a second, much smaller plane: the stored
 *     thumbnail classes a byte holder mints and a client pulls (`drive-xxlarge-thumbnail-rung.md`
 *     D-20). ⚠ Its own ceiling, not the file's rules: a rung is cheap, re-fetchable and belongs to
 *     no folder, so it follows neither the file's pin nor its policy.
 *
 * ⚠ The two cannot fight: the download half only ever fetches `KEEP_OFFLINE`
 * content, and no eviction touches it. Nothing downloaded in step 1 is a
 * candidate in step 2, so the ordering is safe by construction rather than by luck.
 *
 * ⚠⚠ **One pass at a time.** A hub starts two within a minute, its own loop's and the schedule's. Both would fetch the
 * same files in the same order into the same partial, and two fetches of one file can put a damaged copy in its place
 * (`docs/tech-debt.md`, "Two concurrent fetches of one file's bytes").
 *
 * Self-driving and param-less: reads the device's [org.tenshu.core.file.sync.SyncRuleSet]
 * off the DB, walks the file tree, and materialises the missing `KEEP_OFFLINE`
 * bytes via `OnDemandResolution.resolve` (the same fetch-and-persist a client
 * `getRemoteFile` triggers, minus the round-trip). Best-effort per file — one
 * failed fetch (offline, decode error) is skipped, not fatal. No-op without a
 * [deviceId] (test / pre-sync wirings); an absent `OnDemandResolution` component
 * skips only the download half — the ceiling still applies, since eviction needs
 * nothing but the file database.
 */
internal class OfflineKeeperImplementation(
    private val fileDatabase: FileDatabase,
    private val deviceId: String?,
    /**
     * The content-emit journal, read-only: [org.tenshu.sync.common.FileContentSyncEmitter.hasQueuedContentFor]
     * is how both sweeps learn that bytes have not reached the relay yet.
     *
     * ⚠⚠ Null — a narrowed harness, a pre-sync wiring — reads as "nothing is owed", which is a
     * fail-open. It is sound here only because a proxy with no content emitter has no relay to owe
     * bytes to: nothing journalled them, so nothing is waiting to be sent. Production always passes
     * the holder (`FileServiceProxyImplementationFactory`), and `initSyncService` fills it before
     * the scheduler can dispatch this operation.
     *
     * ⚠ Its other effect, on the thumbnail plane: a null emitter records every eviction as
     * published, so the sentinel is the only thing a byte holder consults and the class is not
     * re-minted.
     */
    private val syncBlockEmitterHolder: SyncBlockEmitterHolder? = null,
    /** Whether the current network is metered: the download half waits for an unmetered one. */
    private val meteredNetwork: org.tenshu.file.proxy.MeteredNetworkSignal = org.tenshu.file.proxy.MeteredNetworkSignal.Unknown,
    /** Whether the relay is out of reach: then no cache is dropped for a download that cannot happen. Null reads as online. */
    private val isOffline: (() -> Boolean)? = null,
    private val report: OfflineKeeperReport? = null,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val device = deviceId ?: return null as T
        onePass.withLock { pass(sessionContext, device) }
        return null as T
    }

    private suspend fun pass(sessionContext: SessionContext, device: String) {
        val number = report?.begin() ?: 0
        val ruleSet = sessionContext.readFileSyncRuleSet(device)

        val rootId = DataId.StringDataId.create(
            context = sessionContext.context,
            type = File.ID,
            keyValue = "/",
        )
        val paths = mutableListOf<String>()
        collectFilePaths(sessionContext, rootId, paths)

        val minFreeSpaceBytes = sessionContext.readLongDeviceSetting(
            deviceId = device,
            preferenceId = FileSyncPreferences.MinFreeSpaceBytes.id,
            fallback = FileSyncPreferences.MinFreeSpaceBytes.default,
        )
        // ⚠ Before the download half: a copy another device's edit made outdated would read as "already here".
        // ⚠⚠ Best-effort: whatever is wrong with the copies, a hub still has to fetch, and a full disk to evict.
        var outdated = emptySet<String>()
        val copies = syncBlockEmitterHolder?.let { ReplacedCopies(sessionContext, fileDatabase, it, { deviceId }) }
        bestEffort("OfflineKeeper -> checking for replaced copies") { copies?.let { outdated = it.sweep(paths) } }
        val isAllHere = downloadKeptOffline(sessionContext, ruleSet, paths, outdated, minFreeSpaceBytes)
        if (report != null && isAllHere && isOffline?.invoke() != true) {
            // ⚠ After the downloads: a fetch does not say that it got nothing, and the old copy is still there then.
            bestEffort("OfflineKeeper -> checking what is here now") { if (copies?.areAllCurrent() != false) report.finish(number) }
        }
        evictOverCeiling(sessionContext, device, ruleSet, paths, minFreeSpaceBytes)
        sessionContext.evictThumbnailCache(fileDatabase, device, syncBlockEmitterHolder, ruleSet, paths, ThumbnailCachePolicy.NATIVE)
    }

    /**
     * The download half.
     *
     * ⚠⚠ It leaves the free-disk floor alone. What is kept offline is never evicted, so a device that keeps more than
     * its disk holds would fill it, and everything else on that disk stops with it: a hub's database and the journal it
     * writes before it runs a command (threat model T-HD-02).
     *
     * An [outdated] copy stays until the new content is complete, and is then replaced by it in one step.
     *
     * @return whether everything that is kept offline is here now ([OfflineKeeperReport.complete]).
     */
    private suspend fun downloadKeptOffline(
        sessionContext: SessionContext,
        ruleSet: SyncRuleSet,
        paths: List<String>,
        outdated: Set<String>,
        minFreeSpaceBytes: Long,
    ): Boolean {
        val resolver = sessionContext.context.onDemandResolution() ?: return false
        val files = paths.map { it to (it !in outdated && fileDatabase.fileSize(it) != null) }
        val cache = EvictableCache(sessionContext, ruleSet, paths)
        var withoutRoom = 0
        var failed = 0
        val isMetered = meteredNetwork.isMetered()
        for (path in selectKeepOfflineDownloads(ruleSet, files, metered = isMetered)) {
            val entityId = DataId.StringDataId.create(
                context = sessionContext.context,
                type = File.ID,
                keyValue = path,
            )
            if (!cache.makeRoomFor(path, sessionContext.recordedSize(entityId), minFreeSpaceBytes)) {
                withoutRoom++
                continue
            }
            val isFetched = try {
                resolver.resolve(
                    sessionContext = sessionContext,
                    entityId = entityId,
                    propertyId = File.Data.id,
                    params = null,
                ) !is TResult.Failure && fileDatabase.fileSize(path) != null
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                // Best-effort: a single failed fetch (offline, decode) is skipped.
                false
            }
            if (!isFetched && !sessionContext.isNowhere(entityId)) failed++
        }
        if (withoutRoom > 0) {
            println("OfflineKeeper -> $withoutRoom kept-offline file(s) not fetched: they would leave less than $minFreeSpaceBytes bytes free")
        }
        if (failed > 0) println("OfflineKeeper -> $failed kept-offline file(s) could not be fetched")
        return withoutRoom == 0 && failed == 0 && !(isMetered && selectKeepOfflineDownloads(ruleSet, files).isNotEmpty())
    }

    /** The content a pass may drop to make room for what is kept offline. */
    private inner class EvictableCache(
        private val sessionContext: SessionContext,
        private val ruleSet: SyncRuleSet,
        private val paths: List<String>,
    ) {
        /** What the last walk found to drop, so a device with nothing to give up walks its files once and not per download. */
        private var evictableBytes = Long.MAX_VALUE / 2

        /** `false` when fetching [sizeBytes] for [path] would leave less than [minFreeSpaceBytes], whatever is dropped. */
        suspend fun makeRoomFor(path: String, sizeBytes: Long, minFreeSpaceBytes: Long): Boolean {
            val available = fileDatabase.availableSpaceBytes()
            if (available == null || minFreeSpaceBytes <= 0L) return true
            // ⚠⚠ What an interrupted fetch left is free again: the next fetch of the path starts by deleting it. Counted
            // as used, it would keep its own file out for good.
            val partial = fileDatabase.fileSize(path + ExternalPropertyWriter.PARTIAL_SUFFIX) ?: 0L
            val left = available + partial - sizeBytes.coerceIn(0L, Long.MAX_VALUE / 2)
            if (left >= minFreeSpaceBytes) return true
            if (isOffline?.invoke() == true || left + evictableBytes < minFreeSpaceBytes) return false
            // ⚠⚠ Read again for every drop: a download takes minutes, and a file edited meanwhile holds bytes the relay has
            // never seen.
            val cached = cachedFiles(sessionContext, paths)
                .filter { ruleSet.effectivePolicy(it.path) != SyncPolicy.KEEP_OFFLINE }
            evictableBytes = cached.sumOf { it.sizeBytes }
            if (left + evictableBytes < minFreeSpaceBytes) return false
            val dropped = selectCacheEvictions(
                ruleSet = ruleSet,
                cached = cached,
                maxLocalBytes = 0L,
                availableSpaceBytes = left,
                minFreeSpaceBytes = minFreeSpaceBytes,
            )
            dropped.forEach(fileDatabase::deleteFile)
            return true
        }
    }

    private companion object {
        val onePass = Mutex()
    }

    /** Whether there is nothing to fetch for this file yet: its row names no content, or its device has still to send it. */
    private suspend fun SessionContext.isNowhere(entityId: DataId): Boolean {
        val row = database.getData(entityId, asEntity = true) ?: return true
        val contentId = (resolveProperty(row, propertyRef(File.ContentId.id)) as? TString)?.get()?.takeIf { it.isNotEmpty() } ?: return true
        return syncBlockEmitterHolder?.fileContentEmitter?.contentResolvability(entityId, contentId) == ContentResolvability.ABSENT
    }

    /** What the file's row says it weighs; `0` when it says nothing, so it is fetched as long as the floor holds. */
    private fun SessionContext.recordedSize(entityId: DataId): Long {
        val row = database.getData(entityId, asEntity = true) ?: return 0L
        return (resolveProperty(row, propertyRef(File.Size.id)) as? TInteger)?.get() ?: 0L
    }

    /**
     * The evict half (`retention-quota-model.md` Face B). Runs *after* the download
     * half so a pin fetched in this same pass is already visible as pinned-and-local
     * — it is exempt either way, but the free-disk floor sees the disk as it now is.
     */
    private suspend fun evictOverCeiling(
        sessionContext: SessionContext,
        deviceId: String,
        ruleSet: SyncRuleSet,
        paths: List<String>,
        minFreeSpaceBytes: Long,
    ) {
        val maxLocalBytes = sessionContext.readLongDeviceSetting(
            deviceId = deviceId,
            preferenceId = FileSyncPreferences.MaxLocalBytes.id,
            fallback = FileSyncPreferences.MaxLocalBytes.default,
        )
        val evictions = selectCacheEvictions(
            ruleSet = ruleSet,
            cached = cachedFiles(sessionContext, paths),
            maxLocalBytes = maxLocalBytes,
            availableSpaceBytes = fileDatabase.availableSpaceBytes(),
            minFreeSpaceBytes = minFreeSpaceBytes,
        )
        if (evictions.isEmpty()) return

        evictions.forEach { path ->
            fileDatabase.deleteFile(path)
        }
    }

    /** The local bytes a sweep may count: everything on disk the relay already has. */
    private suspend fun cachedFiles(sessionContext: SessionContext, paths: List<String>): List<CachedFile> {
        val emitter = syncBlockEmitterHolder?.fileContentEmitter
        // ⚠ Once for the pass, not per file: asked by path, the journal is read whole each time.
        val queuedAt = emitter?.queuedContentPaths().orEmpty()
        val queuedKeys = queuedAt.mapTo(HashSet()) { spellingFreeKey(it) }
        val cached = mutableListOf<CachedFile>()
        for (path in paths) {
            // ⚠ A dot-segment key holds no bytes of its own to count or evict.
            if (hasDotSegment(path)) continue
            val size = fileDatabase.fileSize(path) ?: continue
            // ⚠⚠ **Bytes this device still owes the relay are not cache.** Deleting them loses the
            // only copy: the journalled emit names a `filePath` that no longer exists, so it can
            // never be sent, and the `File` row is left pointing at content that is nowhere — the
            // `retention-quota-model.md` §2 confusion between durable content and the delivery log.
            // The thumbnail sweep below asks the same question.
            //
            // ⚠⚠ **Not insurance against the ceiling alone.** The cache ceiling is off by default,
            // but the *free-disk floor* beside it is on by default at 1 GiB, and
            // `selectCacheEvictions` takes `max(overCeiling, overFloor)` — so on any device under a
            // gigabyte free, this sweep reaches files whose only copy is local.
            //
            // ⚠⚠ Asked as `hasQueuedContentFor`, never `queuedContentBytesFor(...) > 0`: the byte
            // figure is a quota answer and reads `0` for a journalled intent that weighs nothing —
            // an empty file, or one whose path no longer sizes — which is precisely the row this
            // guard exists to spare.
            //
            // ⚠ Excluded from the **candidate set**, so these bytes are not counted toward the
            // ceiling either (`FileSyncPreferences.MaxLocalBytes`): counting bytes eviction may not
            // spend makes the ceiling unsatisfiable, and a sweep that cannot satisfy it evicts
            // everything it *is* allowed to touch, forever. The device therefore holds `pinned +
            // unsent + at most the ceiling`; bounding the total is the free-disk floor's job.
            val dataId = DataId.StringDataId.create(
                context = sessionContext.context,
                type = File.ID,
                keyValue = path,
            )
            if (emitter?.hasQueuedContentFor(dataId, File.Data.id) == true) continue
            // ⚠⚠ Asked by the path as well: the row of a file whose edit lost against another device's names that
            // device's content, while this device's own version still waits here to go out.
            if (path in queuedAt) continue
            // ⚠⚠ By file, not by name: an upload of "/Report.pdf" on a Mac writes into the "/report.pdf" that is there.
            if (spellingFreeKey(path) in queuedKeys && emitter?.hasQueuedContentAt(path) == true) continue
            // ⚠⚠ Nor is an edit whose write was cut off: the relay never heard of it.
            if (LocalFileWrites.isUnfinished(fileDatabase, path)) continue
            cached += CachedFile(
                path = path,
                sizeBytes = size,
                lastModifiedMs = fileDatabase.lastModifiedMs(path),
            )
        }
        return cached
    }
}
