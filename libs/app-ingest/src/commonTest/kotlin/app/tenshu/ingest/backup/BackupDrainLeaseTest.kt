package app.tenshu.ingest.backup

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The one-drainer lease by itself (`photos-ios-standalone-library.md` §6.4): who may take it, when
 * a holder gives way, and when a hold lapses. [TwoDrainersOnePhoneTest] runs the same cases through
 * two real drains.
 */
class BackupDrainLeaseTest {

    private val store = InMemoryLeaseStore()
    private var clock = 1_000_000L
    private var driveInstalled = false

    private fun drive(token: String = "d1") =
        BackupDrainLease(BackupDrainer.DRIVE, store, token, now = { clock })

    private fun photos(token: String = "p1") =
        BackupDrainLease(BackupDrainer.PHOTOS, store, token, now = { clock }, mayDrain = { !driveInstalled })

    @Test
    fun aFreeLeaseGoesToWhoeverAsksFirst_andTheOtherIsTurnedAway() = runTest {
        val photos = photos()
        val drive = drive()
        assertIs<DrainGrant.Granted>(photos.acquire())
        assertIs<DrainGrant.Denied>(drive.acquire())

        store.record = DrainLeaseRecord()
        assertIs<DrainGrant.Granted>(drive.acquire())
        assertIs<DrainGrant.Denied>(photos.acquire())
    }

    @Test
    fun photosNeverTakesTheLeaseWhileDriveIsInstalled() = runTest {
        driveInstalled = true
        assertEquals(DrainGrant.Denied(retryAfterMs = null), photos().acquire())
        assertEquals(null, store.record.holder)
    }

    @Test
    fun photosGivesUpAHoldAsSoonAsItLearnsDriveIsInstalled() = runTest {
        val photos = photos()
        photos.acquire()
        driveInstalled = true
        assertFalse(photos.stillHeld())
        assertEquals(null, store.record.holder)
        assertIs<DrainGrant.Granted>(drive().acquire())
    }

    @Test
    fun driveAsksALivePhotosToGiveWay_andGetsTheLeaseAtPhotosNextFile() = runTest {
        val photos = photos()
        val drive = drive()
        photos.acquire()

        val turnedAway = assertIs<DrainGrant.Denied>(drive.acquire())
        assertEquals(BackupDrainLease.HAND_OVER_POLL_MS, turnedAway.retryAfterMs)
        // Mid-file the hold is kept: the file in hand is finished by the app that started it.
        photos.renew()
        assertEquals("photos", store.record.holder)
        // At the file boundary Photos gives way, and may not take the lease back before Drive does.
        assertFalse(photos.stillHeld())
        assertIs<DrainGrant.Denied>(photos.acquire())
        assertIs<DrainGrant.Granted>(drive.acquire())
    }

    @Test
    fun photosNeverAsksALiveDriveToGiveWay() = runTest {
        val drive = drive()
        drive.acquire()
        assertIs<DrainGrant.Denied>(photos().acquire())
        assertEquals(null, store.record.wantedBy)
        assertTrue(drive.stillHeld())
    }

    @Test
    fun aHoldLapsesOneLeaseLengthAfterItsLastRenewal_notBefore() = runTest {
        drive().acquire()
        val photos = photos()

        clock += BackupDrainLease.DEFAULT_TTL_MS - 1
        assertIs<DrainGrant.Denied>(photos.acquire())
        clock += 1
        assertIs<DrainGrant.Granted>(photos.acquire())
    }

    @Test
    fun renewingKeepsAHoldPastOneLeaseLength() = runTest {
        val drive = drive()
        drive.acquire()
        repeat(5) {
            clock += BackupDrainLease.DEFAULT_TTL_MS / 3
            drive.renew()
        }
        assertIs<DrainGrant.Denied>(photos().acquire())
    }

    @Test
    fun aHolderWhoseLeaseLapsedAndWasTakenNeverGetsItBackMidDrain() = runTest {
        val photos = photos()
        photos.acquire()
        clock += BackupDrainLease.DEFAULT_TTL_MS
        val drive = drive()
        assertIs<DrainGrant.Granted>(drive.acquire())

        assertFalse(photos.stillHeld())
        photos.renew()
        photos.release(completed = true)
        assertEquals("drive", store.record.holder)
        assertTrue(drive.stillHeld())
    }

    @Test
    fun aRelaunchedAppDoesNotOwnItsPredecessorsHold() = runTest {
        photos(token = "before-the-kill").acquire()
        val relaunched = photos(token = "after-the-kill")
        assertFalse(relaunched.stillHeld())
        // It may take the lease again as the same app: its own earlier process cannot be draining.
        assertIs<DrainGrant.Granted>(relaunched.acquire())
    }

    @Test
    fun aStampFromAClockSetForwardCountsAsLapsed() = runTest {
        store.record = DrainLeaseRecord(holder = "drive", token = "x", renewedAtMs = clock + 10 * BackupDrainLease.DEFAULT_TTL_MS)
        assertIs<DrainGrant.Granted>(photos().acquire())
    }

    @Test
    fun theFirstDrainAfterAnotherAppIsAHandOver_andItsOwnNextOneIsNot() = runTest {
        val drive = drive()
        assertEquals(DrainGrant.Granted(handOver = true), drive.acquire(), "no app on record: nothing is trusted")
        drive.release(completed = true)
        assertEquals(DrainGrant.Granted(handOver = false), drive.acquire())
        drive.release(completed = true)

        val photos = photos()
        assertEquals(DrainGrant.Granted(handOver = true), photos.acquire())
        // A drain that did not reach its end leaves the cursors the other app's.
        photos.release(completed = false)
        assertEquals(DrainGrant.Granted(handOver = true), photos.acquire())
        photos.release(completed = true)
        assertEquals(DrainGrant.Granted(handOver = false), photos.acquire())
    }

    @Test
    fun aPartDrainByTheOtherApp_makesTheFirstAppsNextDrainAHandOver() = runTest {
        val drive = drive()
        drive.acquire()
        drive.release(completed = true)

        // Photos drains a file or two and is turned away: it finished nothing.
        val photos = photos()
        photos.acquire()
        photos.release(completed = false)

        assertEquals(DrainGrant.Granted(handOver = true), drive.acquire(), "Photos moved the cursor in between")
    }

    @Test
    fun theFileInHandKeepsItsHold_whileTheNextFileGivesWay() = runTest {
        val photos = photos()
        photos.acquire()
        assertIs<DrainGrant.Denied>(drive().acquire())

        assertTrue(photos.holds(), "the cursor of the file in hand is still Photos' to write")
        assertEquals("photos", store.record.holder)
        assertFalse(photos.stillHeld(), "the next file is Drive's")
        assertFalse(photos.holds())
    }

    @Test
    fun aHoldThatLapsedAndWasTaken_isNotHeldForTheFileInHand() = runTest {
        val photos = photos()
        photos.acquire()
        clock += BackupDrainLease.DEFAULT_TTL_MS
        drive().acquire()
        assertFalse(photos.holds())
    }

    @Test
    fun anEngineBeingTornDown_cannotGiveBackItsSuccessorsHold() = runTest {
        val old = drive(token = "engine-1")
        old.acquire()
        // The graph is rebuilt: the new engine takes the lease while the old drain winds down.
        val new = drive(token = "engine-2")
        assertIs<DrainGrant.Granted>(new.acquire())

        old.release(completed = true)

        assertEquals("engine-2", store.record.token, "the old engine's release reached only its own hold")
        assertEquals(null, store.record.trusted)
        assertTrue(new.holds())
        assertFalse(old.holds())
    }

    @Test
    fun aRecordFromANewerBuildIsNeitherTakenNorWritten() = runTest {
        val theirs = "2|drive|t-9|${clock}|||drive|a-field-this-build-does-not-know"
        store.text = theirs
        val photos = photos()

        assertIs<DrainGrant.Denied>(photos.acquire())
        assertFalse(photos.stillHeld())
        assertFalse(photos.holds())
        photos.renew()
        photos.release(completed = true)

        assertEquals(theirs, store.text)
    }

    @Test
    fun aStoreThatCannotBeReadIsNeverAHold() = runTest {
        val photos = photos()
        photos.acquire()
        store.unreadable = true
        assertFalse(photos.stillHeld())
        assertFalse(photos.holds())
        assertIs<DrainGrant.Denied>(drive().acquire())
    }

    @Test
    fun theRecordSurvivesItsOwnEncoding_andGarbageReadsAsEmpty() {
        val record = DrainLeaseRecord("photos", "t-1", 42, "drive", 43, "photos")
        assertEquals(record, DrainLeaseRecord.decode(record.encode()))
        assertEquals(DrainLeaseRecord(), DrainLeaseRecord.decode(DrainLeaseRecord().encode()))
        assertEquals(DrainLeaseRecord(), DrainLeaseRecord.decode("not a lease"))
        assertEquals(DrainLeaseRecord(), DrainLeaseRecord.decode(null))
    }
}

/** One device's lease record, for the two apps of a test. Kept as text, as the device's file is. */
class InMemoryLeaseStore : DrainLeaseStore {
    var text: String? = null
    var unreadable = false

    var record: DrainLeaseRecord
        get() = DrainLeaseRecord.decode(text)
        set(value) { text = value.encode() }

    override fun <T> update(change: (DrainLeaseRecord) -> Pair<DrainLeaseRecord, T>): T? {
        if (unreadable) return null
        val current = DrainLeaseRecord.decode(text)
        val (next, result) = change(current)
        if (next != current) text = next.encode()
        return result
    }
}
