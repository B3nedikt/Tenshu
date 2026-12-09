package org.tenshu.file.impl

import kotlinx.coroutines.CancellationException
import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.db.ObjectStore
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.onDemandResolution
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.File
import org.tenshu.core.file.FileCategory
import org.tenshu.core.file.GetStoredThumbnail
import org.tenshu.core.file.ThumbnailLarge
import org.tenshu.core.file.fileCategoryForName
import org.tenshu.core.file.isTrashedPath
import org.tenshu.core.file.sync.FileSyncPreferences
import org.tenshu.core.schema.propertyRef
import org.tenshu.core.time.clock
import org.tenshu.file.proxy.FileBytesPropertyWriter
import org.tenshu.file.proxy.LargePreviewBackfill
import org.tenshu.file.proxy.LargePreviewBackfillSeams
import org.tenshu.file.proxy.MeteredNetworkSignal
import org.tenshu.file.proxy.decodeRow
import org.tenshu.file.proxy.pagesOfType
import org.tenshu.file.proxy.readLargePreviewBackfillMarker
import org.tenshu.file.proxy.readLongDeviceSetting
import org.tenshu.file.proxy.writeLargePreviewBackfillMarker
import org.tenshu.sync.common.ContentResolvability
import org.tenshu.sync.common.SyncBlockEmitterHolder

/**
 * [org.tenshu.core.file.system.BackfillLargePreviews]'s proxy side: wires the pure
 * [LargePreviewBackfill] to the store, the file database, the on-demand pull and the seams Control
 * supplies (`suite-sync-status.md` §14.2, SS-4b).
 *
 * - **Enumeration** is the thumbnail backfill's bounded type scan over `File` rows, kept to what
 *   Photos shows: an image or a video by name (`fileCategoryForName`, the feed's own derivation),
 *   untrashed (SS-D10, SS-D11). ⚠ A video counts once — its poster is its `LARGE`.
 * - **`present`** is a stat on [FileBytesPropertyWriter.thumbnailPath] for `large`.
 * - **The fetch** is the pull a tile's `GetPreview` makes: `onDemandResolution` for
 *   `File.ThumbnailLarge`, then a stat. When nothing landed the relay is asked whether the rung
 *   exists at all — ⚠⚠ only a definite **ABSENT** records it unavailable; `UNKNOWN` (offline, a
 *   locked realm) is a transient, or an offline phone would write off its whole library.
 * - **The unavailable ledger** is a sentinel beside the rung's path, carrying
 *   [LargePreviewBackfill.FORMAT], as the thumbnail backfill records a decline.
 * - **The free-disk floor** is `FileSyncPreferences.MinFreeSpaceBytes` against
 *   `FileDatabase.availableSpaceBytes()` — the keeper's own floor. ⚠ Unknown free space is not
 *   "none": a platform that cannot tell never reads as low on space.
 *
 * No-op without a [deviceId], an [objectStore] or [seams] (a narrowed harness, or a platform that
 * does not run the pass).
 */
internal class BackfillLargePreviewsImplementation(
    private val fileDatabase: FileDatabase,
    private val objectStore: ObjectStore?,
    private val deviceId: String?,
    private val syncBlockEmitterHolder: SyncBlockEmitterHolder?,
    private val meteredNetwork: MeteredNetworkSignal,
    private val seams: LargePreviewBackfillSeams?,
    private val maxFilesPerRun: Int = LargePreviewBackfill.DEFAULT_MAX_FILES_PER_RUN,
    private val maxBytesPerRun: Long = LargePreviewBackfill.DEFAULT_MAX_BYTES_PER_RUN,
    private val report: (String) -> Unit = ::println,
) : AsyncOperationImplementation {

    /** The last run's outcome, for tests. */
    var lastOutcome: LargePreviewBackfill.Outcome? = null
        private set

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val device = deviceId ?: return null as T
        val store = objectStore ?: return null as T
        val seams = seams ?: return null as T
        val minFreeSpaceBytes = sessionContext.readLongDeviceSetting(
            deviceId = device,
            preferenceId = FileSyncPreferences.MinFreeSpaceBytes.id,
            fallback = FileSyncPreferences.MinFreeSpaceBytes.default,
        )
        val now = { sessionContext.context.clock().nowEpochMillis() }
        lastOutcome = LargePreviewBackfill(
            candidates = { candidates(sessionContext, store) },
            present = { fileDatabase.fileSize(largePath(it.contentId)) != null },
            recordedUnavailable = { candidate ->
                val at = readRecord(unavailablePath(candidate.contentId))
                at != null && now() - at < LargePreviewBackfill.UNAVAILABLE_REVALIDATE_INTERVAL_MS
            },
            fetch = { fetch(sessionContext, it) },
            recordUnavailable = { writeRecord(unavailablePath(it.contentId), now(), "unavailable") },
            failure = { candidate ->
                val at = readRecord(failedPath(candidate.contentId))
                when {
                    at == null -> LargePreviewBackfill.Failure.NONE
                    now() - at < LargePreviewBackfill.FAILED_RETRY_INTERVAL_MS -> LargePreviewBackfill.Failure.RECENT
                    else -> LargePreviewBackfill.Failure.STALE
                }
            },
            recordFailed = { writeRecord(failedPath(it.contentId), now(), "failed") },
            catchingUp = { seams.catchingUp(sessionContext) },
            metered = meteredNetwork::isMetered,
            lowOnSpace = { lowOnSpace(minFreeSpaceBytes) },
            publish = { state, counts -> seams.publish(sessionContext, state, counts, now()) },
            // ⚠ The marker is a synced device setting and a settled library settles every run:
            // write it only when it changes, or a finished pass is a block every half hour.
            writeMarker = { marker ->
                if (sessionContext.readLargePreviewBackfillMarker(device) != marker) {
                    sessionContext.writeLargePreviewBackfillMarker(device, marker)
                }
            },
            maxFilesPerRun = maxFilesPerRun,
            maxBytesPerRun = maxBytesPerRun,
            report = report,
        ).run()
        return null as T
    }

    private fun candidates(
        sessionContext: SessionContext,
        store: ObjectStore,
    ): Sequence<LargePreviewBackfill.Candidate>? {
        val pages = store.pagesOfType(File.ID) ?: return null
        return pages.flatMap { it.asSequence() }.mapNotNull { row ->
            val decoded = sessionContext.decodeRow(store, row) ?: return@mapNotNull null
            val dataId = sessionContext.getDataId(decoded) as? DataId.StringDataId ?: return@mapNotNull null
            val path = dataId.keyValue.get().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            if (isTrashedPath(path)) return@mapNotNull null
            // ⚠ The name decides, before the row is read again: most of a Drive realm is not media,
            // and the second read is the expensive half of this walk.
            val category = fileCategoryForName(path.substringAfterLast('/'))
            if (category != FileCategory.Image && category != FileCategory.Video) return@mapNotNull null
            val stored = sessionContext.database.getData(dataId) as? File ?: return@mapNotNull null
            val contentId = runCatching {
                (sessionContext.resolveProperty(stored, propertyRef(File.ContentId.id)) as? TString)?.get()
            }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            LargePreviewBackfill.Candidate(path = path, contentId = contentId)
        }
    }

    private suspend fun fetch(
        sessionContext: SessionContext,
        candidate: LargePreviewBackfill.Candidate,
    ): LargePreviewBackfill.Fetch {
        val dataId = DataId.StringDataId.create(
            context = sessionContext.context,
            type = File.ID,
            keyValue = candidate.path,
        )
        val resolver = sessionContext.context.onDemandResolution() ?: return LargePreviewBackfill.Fetch.Failed
        try {
            resolver.resolve(
                sessionContext = sessionContext,
                entityId = dataId,
                propertyId = File.ThumbnailLarge.id,
                params = null,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Judged below by what is on disk, and then by what the relay says it has.
        }
        fileDatabase.fileSize(largePath(candidate.contentId))?.let { return LargePreviewBackfill.Fetch.Landed(it) }

        val emitter = syncBlockEmitterHolder?.fileContentEmitter ?: return LargePreviewBackfill.Fetch.Failed
        val resolvability = try {
            emitter.contentResolvability(
                targetEntityId = dataId,
                contentId = FileBytesPropertyWriter.derivedThumbnailContentId(
                    candidate.contentId,
                    GetStoredThumbnail.CLASS_LARGE,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            ContentResolvability.UNKNOWN
        }
        return when (resolvability) {
            ContentResolvability.ABSENT -> LargePreviewBackfill.Fetch.Absent
            // RESOLVABLE yet nothing landed is a fetch that failed; UNKNOWN is never "absent".
            ContentResolvability.RESOLVABLE, ContentResolvability.UNKNOWN -> LargePreviewBackfill.Fetch.Failed
        }
    }

    /**
     * A record's time, or null when there is none or it is of another [LargePreviewBackfill.FORMAT]
     * — so a bumped format asks every recorded still again. The record is `<format>:<epoch millis>`.
     */
    private fun readRecord(path: String): Long? {
        if (fileDatabase.fileSize(path) == null) return null
        val text = runCatching { fileDatabase.readBytes(path)?.get()?.decodeToString() }.getOrNull() ?: return null
        val (format, at) = text.split(':', limit = 2).takeIf { it.size == 2 } ?: return null
        return if (format == LargePreviewBackfill.FORMAT) at.toLongOrNull() else null
    }

    /**
     * ⚠ A write that fails is named, never swallowed: without the record the still is asked again
     * every tick — for a failure, at the head of the list — and that would be its only symptom.
     */
    private fun writeRecord(path: String, at: Long, what: String) {
        runCatching {
            fileDatabase.writeRawByteArray(
                filePath = path,
                bytes = "${LargePreviewBackfill.FORMAT}:$at".encodeToByteArray(),
            )
        }.onFailure { report("LargePreviewBackfill -> could NOT record $path as $what — $it") }
    }

    private fun lowOnSpace(minFreeSpaceBytes: Long): Boolean {
        if (minFreeSpaceBytes <= 0L) return false
        val available = fileDatabase.availableSpaceBytes() ?: return false
        return available < minFreeSpaceBytes
    }

    internal companion object {
        fun largePath(fileContentId: String): String =
            FileBytesPropertyWriter.thumbnailPath(fileContentId, GetStoredThumbnail.CLASS_LARGE)

        /**
         * Where a still with no `LARGE` on the relay is recorded: beside the rung's own path, keyed by
         * the file's `contentId` as the blob is, so a re-upload's new content id starts clean.
         */
        fun unavailablePath(fileContentId: String): String = largePath(fileContentId) + ".unavailable"

        /** Where a failed fetch is recorded, so the next run defers the still instead of starting with it. */
        fun failedPath(fileContentId: String): String = largePath(fileContentId) + ".failed"
    }
}
