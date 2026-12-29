package app.tenshu.control.data

import app.tenshu.ingest.IngestPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.TResult
import org.tenshu.core.TenshuException
import org.tenshu.core.file.system.AlreadyExistsError
import org.tenshu.core.file.system.createFolder
import org.tenshu.core.file.system.uploadSourceFile
import org.tenshu.file.proxy.OfferedSourceFiles
import org.tenshu.core.getOrNull
import org.tenshu.core.ingest.IngestSource
import org.tenshu.core.ingest.SecurityScopedFolderGrant
import org.tenshu.core.ingest.updateSourceStatus
import app.tenshu.macos.MacSecurityScopedBookmark
import org.tenshu.file.client.fileService
import org.tenshu.identity.client.identityService
import org.tenshu.identity.deviceName
import org.tenshu.ingest.client.ingestService
import org.tenshu.preference.client.preferenceService
import org.tenshu.preference.client.readOnceForDeviceOrNull
import org.tenshu.storage.client.status
import org.tenshu.storage.client.storageService
import org.tenshu.sync.client.syncService
import org.tenshu.sync.getSyncStatus
import java.io.File
import java.nio.file.Files
import java.util.UUID

/**
 * Control's in-process desktop ingester (`drive-synced-folders-phase2.md`
 * §4.2/§7). On desktop the resident Control daemon — not Drive — owns the
 * watcher: it reads this device's enabled folder sources from the registry,
 * walks their `watchedPaths`, and uploads new files into the realm through its
 * own in-process [TenshuClient] (the data plane it already owns). No reverse
 * trigger, no app process in the loop — Control *is* the ingester.
 *
 * **v1 shape (decided, all reversible follow-ups):**
 * - **Periodic poll** ([pollIntervalMs]) rather than `WatchService` — simpler +
 *   robust for a resident daemon; a `WatchService` edge-trigger is a refinement.
 * - **In-memory set of handled files** per source (no persisted cursor). A restart
 *   re-scans everything; the content-derived **dedup backstop** (§3.5,
 *   `AlreadyExists → Skip`) makes that idempotent — also why this can run
 *   alongside Drive-desktop's still-present Phase-1 drain without duplicating
 *   files (disabling that redundant Drive drain is a follow-up).
 * - **Images only** (the registry doesn't carry Drive's per-device video toggle).
 * - Gate = the **Synced Folders master switch** + source **enabled** (registry kill
 *   switch) + **storage**; desktop is assumed unmetered, so there is no
 *   network/charging gate.
 *
 * ⚠⚠ The master switch is read here, from the stored row, rather than folded into the
 * registration: `watchedPaths` must keep the selection while backup is off, and Drive need not be
 * running for the switch to hold. Only a stored `true` uploads. An unreadable switch skips the
 * pass, because uploading is the consent decision, and reports nothing, because unknown is not off.
 *
 * The risky logic (the folder walk) is the pure, unit-tested [FolderScanner];
 * this class is the daemon wiring (correctness-by-construction — the in-process
 * upload needs a paired desktop session to exercise live).
 */
class FolderWatcher internal constructor(
    private val io: FolderWatcherIo,
    private val manager: BackgroundIngestManager,
    private val grants: SecurityScopedGrantStore = SecurityScopedGrantStore(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val pollIntervalMs: Long = 30_000L,
    // How often a running pass refreshes its row's pending count. The row syncs, so never per
    // file: one write per photo would be a sync block per photo (the Android controller reports
    // on status changes only). Drive's Synced Folders footer reads this count.
    private val progressIntervalMs: Long = 10_000L,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    constructor(
        client: TenshuClient,
        manager: BackgroundIngestManager,
        grants: SecurityScopedGrantStore = SecurityScopedGrantStore(),
        offered: OfferedSourceFiles,
    ) : this(ClientFolderWatcherIo(client, offered), manager, grants)

    private var started = false
    /** Per source, the files this run has backed up, by path and modification time. */
    private val handledFiles = mutableMapOf<String, MutableSet<String>>()
    /** Sources last reported as ERROR for an unresolvable grant, so the report is sent once. */
    private val reportedUnresolvable = mutableSetOf<String>()
    private var cachedDeviceLabel: String? = null

    /** Begin the resident ingest loop. Idempotent; call once at Control startup. */
    fun start() {
        if (started) return
        started = true
        scope.launch {
            while (isActive) {
                runCatching { tickOnce() }
                delay(pollIntervalMs)
            }
        }
    }

    /** One ingest pass over this device's enabled folder sources. `internal` for tests. */
    internal suspend fun tickOnce() {
        val deviceId = io.deviceId() ?: return
        when (io.backupEnabled(deviceId)) {
            true -> Unit
            false -> return reportBackupOff(deviceId)
            null -> return
        }
        // §5 read-gate: storage is the hard gate (enabled is per-source, below).
        if (!io.hasStorage()) return

        val sources = manager.sources().first().filter {
            it.deviceId == deviceId && it.enabled && it.watchedPaths.isNotBlank()
        }
        if (sources.isEmpty()) return
        // Friendly name for the /Backup/<device>/ root; falls back to the raw
        // deviceId until the Device row resolves. Status reporting still uses the
        // raw deviceId (the registry key), so only the destination path changes.
        val label = deviceLabel(deviceId)
        for (source in sources) {
            // A switch turned off during the previous source's pass; the next tick reports it.
            if (io.backupEnabled(deviceId) != true) return
            ingestSource(deviceId, label, source)
        }
    }

    /**
     * Shows a switched-off source as idle rather than leaving its last "up to date" or "running".
     * ⚠ Only on a change: the row is synced, so an unconditional write is a sync block per poll.
     */
    private suspend fun reportBackupOff(deviceId: String) {
        // Re-enabling should report a folder that is still unreadable.
        reportedUnresolvable.clear()
        manager.sources().first()
            .filter { it.deviceId == deviceId && it.enabled && it.watchedPaths.isNotBlank() }
            .filter { it.status != IngestSource.STATUS_IDLE }
            .forEach { io.reportStatus(it.sourceId, deviceId, IngestSource.STATUS_IDLE, 0) }
    }

    private suspend fun ingestSource(deviceId: String, deviceLabel: String, source: IngestSourceModel) {
        val access = WatchedFolderAccess.open(source.watchedPaths, grants)
        try {
            // A grant Control can no longer open (folder deleted, volume gone, bookmark lost) is
            // not "nothing new": say so once, in the status Control's ingest screen shows,
            // instead of quietly backing up nothing.
            if (access.unresolvable > 0) {
                if (reportedUnresolvable.add(source.sourceId)) {
                    io.reportStatus(
                        source.sourceId, deviceId, IngestSource.STATUS_ERROR, 0,
                    )
                }
            } else if (reportedUnresolvable.remove(source.sourceId)) {
                // Readable again: clear the ERROR even if this pass finds nothing new to upload.
                io.reportStatus(
                    source.sourceId, deviceId, IngestSource.STATUS_UP_TO_DATE, 0,
                )
            }
            // ⚠ Not an mtime watermark: a Finder copy or camera import keeps the photo's original
            // time, so a new file can be older than everything already handled.
            val handled = handledFiles.getOrPut(source.sourceId) { mutableSetOf() }
            val files = FolderScanner.scanNewImages(access.paths, Long.MIN_VALUE)
                .filter { it.handledKey() !in handled }
            if (files.isEmpty()) return

            io.reportStatus(
                source.sourceId, deviceId, IngestSource.STATUS_RUNNING, files.size.toLong(),
            )

            var failed = 0L
            var lastProgressAt = nowMs()
            for ((index, file) in files.withIndex()) {
                // Throttled, see [progressIntervalMs]: the files still to go, this one included.
                if (index > 0 && nowMs() - lastProgressAt >= progressIntervalMs) {
                    io.reportStatus(
                        source.sourceId, deviceId, IngestSource.STATUS_RUNNING, (files.size - index).toLong(),
                    )
                    lastProgressAt = nowMs()
                }
                // Per file, so turning backup off lands at the next file boundary. The upload
                // already in flight finishes: this API has no cancel, and it is one file.
                val enabled = io.backupEnabled(deviceId)
                if (enabled != true) {
                    if (enabled == false) {
                        io.reportStatus(source.sourceId, deviceId, IngestSource.STATUS_IDLE, 0)
                    }
                    return
                }
                val bucket = File(file.absolutePath).parentFile?.name ?: "Backup"
                val destination = backupDestinationFolder(deviceLabel, bucket)
                // A failed file stays unhandled, so the next pass retries it. A file already in
                // the realm is a success (the §3.5 dedup backstop, also what makes a restart safe).
                try {
                    io.upload(destination, file.name, File(file.absolutePath))
                    handled += file.handledKey()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    failed++
                }
            }

            // A pass is not "up to date" while a file failed or a folder cannot be opened.
            io.reportStatus(
                source.sourceId,
                deviceId,
                if (access.unresolvable > 0 || failed > 0) IngestSource.STATUS_ERROR else IngestSource.STATUS_UP_TO_DATE,
                failed,
            )
        } finally {
            access.close()
        }
    }

    /**
     * Resolves Control-owned grants for one pass and keeps every security scope alive until the
     * scan and uploads finish. A raw path (unsandboxed development) passes through unchanged.
     *
     * ⚠⚠ A stale bookmark is re-minted **in Control's [SecurityScopedGrantStore], under the same
     * grant id** — never by rewriting `watchedPaths`. Drive re-registers `watchedPaths` from its
     * selection on every launch, so a refresh written there was put back to the stale value.
     * An unresolvable grant is counted, and never treated as a host path.
     */
    private class WatchedFolderAccess private constructor(
        val paths: List<String>,
        val unresolvable: Int,
        private val scopes: List<MacSecurityScopedBookmark.Access>,
    ) : AutoCloseable {
        override fun close() = scopes.forEach { it.close() }

        companion object {
            fun open(encoded: String, grants: SecurityScopedGrantStore): WatchedFolderAccess {
                val paths = mutableListOf<String>()
                val scopes = mutableListOf<MacSecurityScopedBookmark.Access>()
                var unresolvable = 0
                encoded.split('\n').filter { it.isNotBlank() }.forEach { value ->
                    val grant = SecurityScopedFolderGrant.decode(value)
                    if (grant == null) {
                        // A source saved before the picker refused Drive's own mount lands here too.
                        if (SecurityScopedFolderLocations.isOwnDriveLocation(value)) unresolvable++
                        else paths += value
                        return@forEach
                    }
                    val access = grants.read(grant.grantId)?.let(MacSecurityScopedBookmark::resolve)
                    if (access == null) {
                        unresolvable++
                        return@forEach
                    }
                    if (SecurityScopedFolderLocations.isOwnDriveLocation(access.path)) {
                        access.close()
                        unresolvable++
                        return@forEach
                    }
                    scopes += access
                    paths += access.path
                    // Re-mint while the scope is active; macOS answers stale until we do.
                    if (access.isStale) {
                        MacSecurityScopedBookmark.create(access.path)?.let { grants.replace(grant.grantId, it) }
                    }
                }
                return WatchedFolderAccess(paths, unresolvable, scopes)
            }
        }
    }

    // Friendly device name for the destination root, cached once resolved; while
    // only the deviceId fallback is available the next tick retries (mirrors
    // Drive's TenshuBackupPreferences.deviceLabel).
    private suspend fun deviceLabel(deviceId: String): String {
        cachedDeviceLabel?.let { return it }
        val name = runCatching { io.deviceName(deviceId) }.getOrNull()
        if (name != null) cachedDeviceLabel = name
        return name ?: deviceId
    }

    private fun ScannedFile.handledKey(): String = "$absolutePath|$lastModifiedMillis"

    private fun backupDestinationFolder(deviceLabel: String, bucketName: String): String =
        "/Backup/${sanitizeSegment(deviceLabel)}/${sanitizeSegment(bucketName)}"

    private fun sanitizeSegment(segment: String): String =
        segment.replace('/', '_').replace('\\', '_').trim().ifEmpty { "unknown" }
}

/** What [FolderWatcher] needs from the realm, so a pass can be tested over real temp directories. */
internal interface FolderWatcherIo {
    suspend fun deviceId(): String?
    suspend fun hasStorage(): Boolean

    /** The Synced Folders master switch for [deviceId]; `null` when it could not be read. */
    suspend fun backupEnabled(deviceId: String): Boolean?
    suspend fun deviceName(deviceId: String): String?
    suspend fun upload(parentPath: String, fileName: String, file: File)
    suspend fun reportStatus(sourceId: String, deviceId: String, status: String, pendingCount: Long)
}

internal class ClientFolderWatcherIo(
    private val client: TenshuClient,
    /** This process's proxy's: the watched file is offered to it by name and read by range. */
    private val offered: OfferedSourceFiles,
) : FolderWatcherIo {
    private var cachedDeviceId: String? = null

    override suspend fun deviceId(): String? =
        cachedDeviceId
            ?: client.syncService.getSyncStatus().getOrNull()?.deviceId?.get()
                ?.takeIf { it.isNotBlank() }
                ?.also { cachedDeviceId = it }

    override suspend fun hasStorage(): Boolean =
        client.storageService.status().first()?.hasStorage?.get() == true

    // ⚠ The one-shot read: the observing flows lead with a seeded default.
    override suspend fun backupEnabled(deviceId: String): Boolean? =
        client.preferenceService.readOnceForDeviceOrNull(IngestPreferences.AutoBackupEnabled, deviceId)

    override suspend fun deviceName(deviceId: String): String? =
        client.identityService.deviceName(deviceId)

    /**
     * ⚠⚠ `uploadFile` refuses a missing parent and reports it as a [TResult], not an exception, so
     * the chain is created first and a failure is thrown for the watcher to retry.
     */
    override suspend fun upload(parentPath: String, fileName: String, file: File) {
        val files = client.fileService.defaultFileSystem
        var current = ""
        for (segment in parentPath.split('/').filter { it.isNotBlank() }) {
            current = "$current/$segment"
            files.createFolder(current).requireDoneOrAlreadyThere()
        }
        // ⚠ Never the file's bytes: a watched folder holds videos. This process may read the file
        // (the watch's own grant), so it is offered where it lies, with no copy staged.
        val name = UUID.randomUUID().toString()
        offered.offering(name, { Files.newByteChannel(file.toPath()) }) {
            files.uploadSourceFile(parentPath = parentPath, fileName = fileName, uri = name)
        }.requireDoneOrAlreadyThere()
    }

    private fun TResult<*>.requireDoneOrAlreadyThere() {
        if (this is TResult.Failure<*> && error !is AlreadyExistsError) throw TenshuException(error)
    }

    override suspend fun reportStatus(sourceId: String, deviceId: String, status: String, pendingCount: Long) {
        client.ingestService.updateSourceStatus(sourceId, deviceId, status, pendingCount)
    }
}
