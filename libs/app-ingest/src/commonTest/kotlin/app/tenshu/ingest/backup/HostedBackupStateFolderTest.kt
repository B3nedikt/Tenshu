package app.tenshu.ingest.backup

import org.tenshu.core.ingest.IngestSource
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The Synced Folders footer where another process runs the drain (desktop: Control's
 * FolderWatcher). Its row carries a status and the files still to go, never a total.
 */
class HostedBackupStateFolderTest {

    @Test
    fun aRunCountsUpFromItsFirstPendingCount() {
        val fold = HostedBackupStateFolder()
        assertEquals(
            HostedBackup(BackupState.BackingUp(completed = 0, total = 120, currentFileName = "")),
            fold.next(IngestSource.STATUS_RUNNING, 120, enabled = true),
        )
        val midway = fold.next(IngestSource.STATUS_RUNNING, 80, enabled = true).state as BackupState.BackingUp
        assertEquals(40, midway.completed)
        assertEquals(120, midway.total)
        assertEquals(41, midway.fileInHand) // "Backing up 41 of 120…"
    }

    @Test
    fun theEndOfARunIsUpToDate_andTheNextRunStartsAFreshTotal() {
        val fold = HostedBackupStateFolder()
        fold.next(IngestSource.STATUS_RUNNING, 120, enabled = true)
        assertEquals(HostedBackup(BackupState.UpToDate), fold.next(IngestSource.STATUS_UP_TO_DATE, 0, enabled = true))
        val next = fold.next(IngestSource.STATUS_RUNNING, 3, enabled = true).state as BackupState.BackingUp
        assertEquals(3, next.total)
    }

    @Test
    fun failedFilesAfterASeenRun_countWhatWasUploaded() {
        val fold = HostedBackupStateFolder()
        fold.next(IngestSource.STATUS_RUNNING, 10, enabled = true)
        assertEquals(
            HostedBackup(BackupState.JustFinished(uploaded = 8, failed = 2)),
            fold.next(IngestSource.STATUS_ERROR, 2, enabled = true),
        )
    }

    // The screen opened after the pass (or Drive restarted): the upload count is unknown, and
    // "Backed up 0 files" would be false when most of them made it.
    @Test
    fun failedFilesWithoutTheRun_neverClaimZeroUploaded() {
        assertEquals(
            HostedBackup(BackupState.UpToDate, HostedBackupProblem.FilesFailed(3)),
            HostedBackupStateFolder().next(IngestSource.STATUS_ERROR, 3, enabled = true),
        )
    }

    // FolderWatcher writes ERROR with 0 for a chosen folder it cannot open. Not "Up to date".
    @Test
    fun aFolderControlCannotOpen_isAProblem_notUpToDate() {
        val shown = HostedBackupStateFolder().next(IngestSource.STATUS_ERROR, 0, enabled = true)
        assertEquals(HostedBackupProblem.FolderUnreadable, shown.problem)
    }

    @Test
    fun offOrIdleIsDisabled_andOutOfSpaceIsAPause() {
        val fold = HostedBackupStateFolder()
        assertEquals(HostedBackup(BackupState.Disabled), fold.next(IngestSource.STATUS_RUNNING, 5, enabled = false))
        assertEquals(HostedBackup(BackupState.Disabled), fold.next(IngestSource.STATUS_IDLE, 0, enabled = true))
        assertEquals(
            HostedBackup(BackupState.Paused(BackupPauseReason.OUT_OF_SPACE)),
            fold.next(IngestSource.STATUS_OUT_OF_SPACE, 0, enabled = true),
        )
    }
}
