package org.tenshu.sdk.ios

import app.tenshu.ingest.backup.BackupDrainLease
import app.tenshu.ingest.backup.BackupDrainer
import app.tenshu.ingest.backup.DrainGrant
import app.tenshu.ingest.backup.DrainLeaseRecord
import kotlinx.coroutines.runBlocking
import org.tenshu.core.common.proxy.db.FileAdvisoryLock
import platform.Foundation.NSFileManager
import platform.Foundation.stringWithContentsOfFile
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * The lease record as the file two apps share. Each [AppGroupDrainLeaseStore] here opens its own
 * file description on the lock, which is how two processes contend.
 *
 * ⚠ One process: what two real processes do, one of them suspended, is not shown here.
 */
@OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
class AppGroupDrainLeaseStoreTest {

    private val directory = NSTemporaryDirectory() + "drain-lease-" + NSUUID().UUIDString

    @AfterTest
    fun cleanUp() {
        NSFileManager.defaultManager.removeItemAtPath(directory, error = null)
    }

    @Test
    fun whatOneAppWritesTheOtherReads() {
        val drive = AppGroupDrainLeaseStore(directory)
        val photos = AppGroupDrainLeaseStore(directory)

        drive.update { it.copy(holder = "drive", token = "t", renewedAtMs = 7) to Unit }

        assertEquals(DrainLeaseRecord(holder = "drive", token = "t", renewedAtMs = 7), photos.read())
        assertEquals("drive", photos.update { it to it.holder })
    }

    @Test
    fun aFreshDirectoryHoldsAnEmptyLease() {
        assertEquals(DrainLeaseRecord(), AppGroupDrainLeaseStore(directory).update { it to it })
    }

    @Test
    fun aRecordLockedByAnotherAppIsNotChanged_andAnswersNull() {
        val store = AppGroupDrainLeaseStore(directory)
        store.update { it.copy(trusted = "drive") to Unit }
        val other = FileAdvisoryLock.open("$directory/lease.lock")
        other.lock()
        try {
            assertNull(store.update { it.copy(holder = "photos") to "changed" })
        } finally {
            other.unlock()
            other.close()
        }
        assertEquals(DrainLeaseRecord(trusted = "drive"), store.read())
    }

    @Test
    fun aRecordInALaterFormatIsLeftAsItIs(): Unit = runBlocking {
        val theirs = "2|drive|t|1000000|||drive|more"
        NSFileManager.defaultManager.createDirectoryAtPath(directory, withIntermediateDirectories = true, attributes = null, error = null)
        val path = "$directory/lease.state"
        platform.posix.fopen(path, "w")!!.let { file ->
            platform.posix.fputs(theirs, file)
            platform.posix.fclose(file)
        }
        val photos = BackupDrainLease(BackupDrainer.PHOTOS, AppGroupDrainLeaseStore(directory), "p", now = { 1_000_000L })

        assertIs<DrainGrant.Denied>(photos.acquire())
        photos.release(completed = true)

        assertEquals(theirs, platform.Foundation.NSString.stringWithContentsOfFile(path, platform.Foundation.NSUTF8StringEncoding, null))
        Unit
    }

    @Test
    fun twoAppsOverOneFile_onlyOneHoldsTheLease(): Unit = runBlocking {
        var clock = 1_000_000L
        val drive = BackupDrainLease(BackupDrainer.DRIVE, AppGroupDrainLeaseStore(directory), "d", now = { clock })
        val photos = BackupDrainLease(BackupDrainer.PHOTOS, AppGroupDrainLeaseStore(directory), "p", now = { clock })

        assertIs<DrainGrant.Granted>(photos.acquire())
        assertIs<DrainGrant.Denied>(drive.acquire())
        // Photos gives way at its file boundary; Drive, which asked, takes the lease.
        assertEquals(false, photos.stillHeld())
        assertIs<DrainGrant.Granted>(drive.acquire())
        assertIs<DrainGrant.Denied>(photos.acquire())

        clock += BackupDrainLease.DEFAULT_TTL_MS
        assertIs<DrainGrant.Granted>(photos.acquire())
        Unit
    }
}
