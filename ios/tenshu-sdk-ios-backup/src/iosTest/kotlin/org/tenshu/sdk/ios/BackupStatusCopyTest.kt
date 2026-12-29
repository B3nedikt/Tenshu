package org.tenshu.sdk.ios

import app.tenshu.ingest.backup.BackupFailureKind
import app.tenshu.ingest.backup.BackupPauseReason
import app.tenshu.ingest.backup.BackupState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The backup status as data ([PhotoBackupSurface.statusCopy]), which the Swift footer words in the
 * app's language (`BackupStatusWords`). Each key is a sentence in Drive's catalog, so a key that
 * drifts reads English in German: these pin the key and the figures Swift needs for each state.
 */
class BackupStatusCopyTest {

    private fun copy(state: BackupState) = PhotoBackupSurface.statusCopy(state)

    @Test
    fun aRunningBackup_carriesTheFileInHandAndTheTotal() {
        val c = copy(BackupState.BackingUp(completed = 2, total = 5, currentFileName = "a.jpg"))

        assertEquals("backing_up", c.key)
        assertEquals(3, c.current, "one past the files done, as the capsule counts")
        assertEquals(5, c.total)
        assertEquals("Backing up 3 of 5…", c.text, "the English fallback is the old line")
    }

    @Test
    fun everyPause_namesItsReason_andCountsWhatWaits() {
        val keys = mapOf(
            BackupPauseReason.NO_STORAGE to "paused_no_storage",
            BackupPauseReason.OUT_OF_SPACE to "paused_storage",
            BackupPauseReason.NO_NETWORK to "paused_no_connection",
            BackupPauseReason.METERED_NETWORK to "waiting_wifi",
            BackupPauseReason.NOT_CHARGING to "waiting_charging",
        )
        keys.forEach { (reason, key) ->
            val c = copy(BackupState.Paused(reason, waiting = 4))
            assertEquals(key, c.key, "$reason")
            assertEquals(4, c.waiting)
        }
        assertEquals(BackupPauseReason.entries.toSet(), keys.keys, "a new pause reason needs a key")
    }

    @Test
    fun theSteadyStates() {
        assertEquals("off", copy(BackupState.Disabled).key)
        assertEquals("up_to_date", copy(BackupState.UpToDate).key)
        assertEquals("paused_by_user", copy(BackupState.PausedByUser).key)
    }

    @Test
    fun aFinishedRun_isOneOfThreeSentences() {
        val done = copy(BackupState.JustFinished(uploaded = 3, failed = 0, alreadyInRealm = 2))
        assertEquals("finished", done.key)
        assertEquals(3, done.uploaded)
        assertEquals(2, done.alreadyInRealm)

        val nothing = copy(BackupState.JustFinished(uploaded = 0, failed = 0, alreadyInRealm = 7))
        assertEquals("nothing_new", nothing.key)
        assertEquals(7, nothing.alreadyInRealm)

        val failed = copy(
            BackupState.JustFinished(
                uploaded = 1, failed = 2, failureKind = BackupFailureKind.COULD_NOT_CHECK_REALM,
            ),
        )
        assertEquals("finished_with_failures", failed.key)
        assertEquals(2, failed.failed)
        assertEquals("could_not_check", failed.failureKind)
        assertNull(failed.failureReason, "a typed cause is worded by Swift, not passed as English")
    }

    @Test
    fun aDeviceWithNoRoom_isATypedCause_wordedBySwift() {
        val failed = copy(BackupState.JustFinished(uploaded = 0, failed = 1, failureKind = BackupFailureKind.NOT_ENOUGH_DEVICE_SPACE))

        assertEquals("not_enough_device_space", failed.failureKind)
        assertNull(failed.failureReason)
    }

    @Test
    fun videosLeftOutAsTooLarge_rideOnWhicheverSentenceTheRunEndsWith() {
        val done = copy(BackupState.JustFinished(uploaded = 3, failed = 0, tooLarge = 2))
        assertEquals("finished", done.key)
        assertEquals(2, done.tooLarge)
        assertEquals("Backed up 3 photos · 2 videos too large to back up", done.text)

        val nothing = copy(BackupState.JustFinished(uploaded = 0, failed = 0, alreadyInRealm = 4, tooLarge = 1))
        assertEquals("nothing_new", nothing.key)
        assertEquals(1, nothing.tooLarge)

        assertEquals(0, copy(BackupState.JustFinished(uploaded = 1, failed = 0)).tooLarge)
    }

    @Test
    fun anUntypedFailureReason_isPassedThrough() {
        val c = copy(BackupState.JustFinished(uploaded = 0, failed = 1, failureReason = "disk on fire"))

        assertEquals("finished_with_failures", c.key)
        assertNull(c.failureKind)
        assertEquals("disk on fire", c.failureReason)
    }
}
