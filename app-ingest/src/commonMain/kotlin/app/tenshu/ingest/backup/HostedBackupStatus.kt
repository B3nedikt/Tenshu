package app.tenshu.ingest.backup

import app.tenshu.ingest.DeviceIdentity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.tenshu.core.collection.list.flow
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.getOrNull
import org.tenshu.core.ingest.IngestSource
import org.tenshu.ingest.client.ingestService

/**
 * The backup state of a source whose drain runs in **another process**: desktop Drive's folders,
 * which Control's `FolderWatcher` scans and uploads (`drive-synced-folders-phase2.md` §4.2).
 *
 * ⚠⚠ Drive-desktop's own [SyncedFolderController] only registers the source, so its `state`
 * never leaves the idle states: read there, the Synced Folders footer said "Up to date" for a
 * whole backup. The truth is the [IngestSource] row the drain writes (`updateSourceStatus`).
 */
fun interface HostedBackupStatus {
    fun state(): Flow<HostedBackup>
}

/**
 * What the footer shows for a hosted drain: a [BackupState], or a [problem] the row reports that
 * [BackupState] has no honest member for. ⚠ Kept beside [BackupState], not in it: that sealed type
 * is also the iOS surface's, the notification's and the registry's, none of which see these.
 */
data class HostedBackup(val state: BackupState, val problem: HostedBackupProblem? = null)

sealed interface HostedBackupProblem {
    /** Files failed in a pass whose upload count this screen did not see (opened after it, or a restart). */
    data class FilesFailed(val failed: Int) : HostedBackupProblem

    /** A chosen folder Control can no longer open: deleted, unmounted, or its grant lost. */
    data object FolderUnreadable : HostedBackupProblem
}

/**
 * Folds the [IngestSource] rows for one source on one device into [BackupState]s.
 *
 * The row carries a status and the files still to go, not a total, so the total of a run is the
 * largest pending count seen since it started: "Backing up 3 of 40" while 38 remain.
 */
class HostedBackupStateFolder {
    private var runTotal: Int? = null

    fun next(status: String?, pendingCount: Long?, enabled: Boolean): HostedBackup {
        val pending = (pendingCount ?: 0L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        if (!enabled || status == IngestSource.STATUS_IDLE) {
            runTotal = null
            return HostedBackup(BackupState.Disabled)
        }
        return when (status) {
            IngestSource.STATUS_RUNNING -> {
                val total = maxOf(runTotal ?: 0, pending)
                runTotal = total
                HostedBackup(BackupState.BackingUp(completed = total - pending, total = total, currentFileName = ""))
            }
            // FolderWatcher's ERROR count is the files that failed this pass; 0 means a chosen
            // folder it could not open. Neither is ever "Up to date" (§8c).
            IngestSource.STATUS_ERROR -> {
                val total = runTotal
                runTotal = null
                when {
                    pending == 0 -> HostedBackup(BackupState.UpToDate, HostedBackupProblem.FolderUnreadable)
                    // ⚠ Without the run's total the upload count is unknown, never 0.
                    total == null -> HostedBackup(BackupState.UpToDate, HostedBackupProblem.FilesFailed(pending))
                    else -> HostedBackup(BackupState.JustFinished(uploaded = (total - pending).coerceAtLeast(0), failed = pending))
                }
            }
            IngestSource.STATUS_OUT_OF_SPACE -> {
                runTotal = null
                HostedBackup(BackupState.Paused(BackupPauseReason.OUT_OF_SPACE))
            }
            // UP_TO_DATE, and PAUSED_POLICY, whose reason the row does not carry (the desktop
            // drain never writes it): never a guessed pause reason.
            else -> {
                runTotal = null
                HostedBackup(BackupState.UpToDate)
            }
        }
    }
}

/** The real [HostedBackupStatus]: this device's row for [sourceId], over Control's `:ingest-service`. */
class IngestRecordBackupStatus(
    private val client: TenshuClient,
    private val sourceId: String = GALLERY_SOURCE_ID,
    private val identity: DeviceIdentity = DeviceIdentity(client),
) : HostedBackupStatus {

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun state(): Flow<HostedBackup> =
        // ⚠ await(), never awaitOrNull(): a read flow resolved once at subscribe time and then
        // completed would leave the footer dead for the screen's life when Control is slow to come
        // up (DeviceIdentity's own warning). await() retries until the id resolves.
        flow { emit(identity.await()) }
            .flatMapLatest { deviceId ->
                val folder = HostedBackupStateFolder()
                client.ingestService.sources.flow().map { result ->
                    val row = result.getOrNull()
                        ?.toList()
                        ?.filterIsInstance<IngestSource>()
                        ?.firstOrNull { it.sourceId.get() == sourceId && it.deviceId.get() == deviceId }
                    if (row == null) {
                        HostedBackup(BackupState.Disabled)
                    } else {
                        folder.next(row.lastStatus?.get(), row.pendingCount?.get(), row.enabled.get())
                    }
                }
            }
            // A transport drop must not reach the screen's scope: it keeps the last state shown
            // and stops following, as the in-process controller's StateFlow never threw.
            .catch { e -> if (e is CancellationException) throw e }
            .distinctUntilChanged()
}
