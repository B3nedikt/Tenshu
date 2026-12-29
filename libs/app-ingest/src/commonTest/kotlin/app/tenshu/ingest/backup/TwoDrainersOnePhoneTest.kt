package app.tenshu.ingest.backup

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Drive and Photos on one iPhone, each with its own backup engine over the **same** settings,
 * cursors and realm (`photos-ios-standalone-library.md` §6.4). Whatever the order of launches,
 * installs and removals, a photo's bytes are uploaded once.
 *
 * ⚠ Every case runs with the skip-duplicates setting **off**: none of this may lean on it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TwoDrainersOnePhoneTest {

    private val phone = Phone(photoCount = 5)

    @Test
    fun driveAppearsWhilePhotosDrains_photosStopsAtItsNextFile_andDriveCarriesOn() = runTest {
        val photos = phone.app(BackupDrainer.PHOTOS, backgroundScope)
        val drive = phone.app(BackupDrainer.DRIVE, backgroundScope)

        phone.holdUploadOf("IMG_2")
        val photosDrain = async { photos.controller.ingestAndAwait() }
        runCurrent()
        assertEquals(listOf("IMG_1"), phone.uploadedNames(), "Photos is mid-file on IMG_2")

        // Drive is installed and launched: it asks, and is turned away while Photos' file is in hand.
        drive.controller.ingestAndAwait()
        assertEquals(listOf("IMG_1"), phone.uploadedNames())

        phone.letUploadsThrough()
        photosDrain.await()
        assertEquals(listOf("IMG_1", "IMG_2"), phone.uploadedNames(), "Photos finished its file and no more")
        assertEquals("2", phone.cursor(), "and wrote that file's cursor, though Drive was waiting")

        phone.offered.clear()
        drive.controller.ingestAndAwait()
        assertEquals(listOf("IMG_3", "IMG_4", "IMG_5"), phone.offered, "Drive does not read IMG_2 again")
        phone.assertEveryPhotoUploadedOnce()
        assertEquals(listOf("drive", "drive", "drive"), phone.uploaders().drop(2))
    }

    @Test
    fun driveDisappearsMidDrain_photosTakesOverOnceTheLeaseLapsed_withoutUploadingWhatFinished() = runTest {
        val drive = phone.app(BackupDrainer.DRIVE, backgroundScope)
        phone.driveInstalled = true
        val photos = phone.app(BackupDrainer.PHOTOS, backgroundScope)

        phone.holdUploadOf("IMG_3")
        val driveDrain = launch { drive.controller.ingestAndAwait() }
        runCurrent()
        // Drive is removed mid-file: its process is gone, with the lease still in its name.
        phone.killed += BackupDrainer.DRIVE
        driveDrain.cancel()
        phone.driveInstalled = false
        phone.letUploadsThrough()

        photos.controller.ingestAndAwait()
        assertEquals(listOf("IMG_1", "IMG_2"), phone.uploadedNames(), "Drive's lease has not lapsed yet")

        phone.clock += BackupDrainLease.DEFAULT_TTL_MS
        photos.controller.ingestAndAwait()
        phone.assertEveryPhotoUploadedOnce()
        assertEquals(listOf("drive", "drive", "photos", "photos", "photos"), phone.uploaders())
    }

    @Test
    fun bothLaunchedInTheSameMinute_onlyOneDrains() = runTest {
        // Photos has not learned yet that Drive is installed.
        val photos = phone.app(BackupDrainer.PHOTOS, backgroundScope)
        val drive = phone.app(BackupDrainer.DRIVE, backgroundScope)

        phone.holdUploadOf("IMG_1")
        val first = async { photos.controller.ingestAndAwait() }
        val second = async { drive.controller.ingestAndAwait() }
        runCurrent()
        phone.letUploadsThrough()
        first.await()
        second.await()
        // Whoever was turned away drains what is left at its next run.
        drive.controller.ingestAndAwait()

        phone.assertEveryPhotoUploadedOnce()
    }

    /**
     * The engine asks for the right again with nothing between the answer and the upload.
     *
     * ⚠ Run with a realm that **keeps both** files of one name, as a fix for same-named photos
     * would: today's refusal of an existing path would hide a missing check here, and the lease
     * must not lean on it. Photos is trusted, so no content check runs either.
     */
    @Test
    fun aHolderSuspendedBeforeItsUploadPastItsLease_uploadsNothingWhenItWakes() = runTest {
        phone.keepsBothOfOneName = true
        val photos = phone.app(BackupDrainer.PHOTOS, backgroundScope)
        val drive = phone.app(BackupDrainer.DRIVE, backgroundScope)
        photos.controller.ingestAndAwait()
        assertEquals(5, phone.uploads.size)

        // A new photo. iOS suspends Photos after it took the file up, before the upload starts.
        phone.addPhoto()
        phone.holdBeforeUpload(by = BackupDrainer.PHOTOS)
        val photosDrain = async { photos.controller.ingestAndAwait() }
        runCurrent()
        // Its lease lapses and Drive backs the photo up.
        phone.clock += BackupDrainLease.DEFAULT_TTL_MS
        drive.controller.ingestAndAwait()
        assertEquals("drive", phone.uploaders().last())

        phone.letUploadsThrough()
        photosDrain.await()

        assertEquals(1, phone.uploadedNames().count { it == "IMG_6" }, "Photos found its hold gone and sent nothing")
        assertEquals("6", phone.cursor())
    }

    /**
     * ⚠⚠ The window that is **still open** (`photos-ios-standalone-library.md` §6.4): the upload
     * checks the destination path first and saves the row last, and this test's upload does the
     * same. A holder suspended *between the two* for longer than its lease saves over the row the
     * other app wrote meanwhile. Pinned here so that closing it (the save refusing a row that
     * appeared since the check) turns this test red, and so that nobody reads the lease as
     * covering it.
     */
    @Test
    fun aHolderSuspendedInsideTheUploadPastItsLease_stillSendsThatOneFileTwice_knownOpen() = runTest {
        val photos = phone.app(BackupDrainer.PHOTOS, backgroundScope)
        val drive = phone.app(BackupDrainer.DRIVE, backgroundScope)

        phone.holdUploadOf("IMG_2", by = BackupDrainer.PHOTOS)
        val photosDrain = async { photos.controller.ingestAndAwait() }
        runCurrent()
        phone.clock += BackupDrainLease.DEFAULT_TTL_MS
        drive.controller.ingestAndAwait()
        phone.letUploadsThrough()
        photosDrain.await()

        assertEquals(2, phone.uploadedNames().count { it == "IMG_2" }, "the one file in hand, and only it")
        assertEquals(6, phone.uploads.size)
        assertEquals(5, phone.realmSize(), "one row per photo all the same")
        assertEquals("5", phone.cursor(), "a lapsed holder wrote no cursor")
    }

    @Test
    fun photosGaveWayToADriveThatNeverCame_drainsAgain_andShowsNoSummaryInBetween() = runTest {
        val photos = phone.app(BackupDrainer.PHOTOS, backgroundScope)
        val drive = phone.app(BackupDrainer.DRIVE, backgroundScope)

        phone.holdUploadOf("IMG_2")
        photos.controller.start()
        runCurrent()
        // Drive asks for the drain, and is suspended before it ever takes it.
        assertEquals(DrainGrant.Denied(BackupDrainLease.HAND_OVER_POLL_MS), drive.right.acquire())
        phone.letUploadsThrough()
        runCurrent()

        assertEquals(listOf("IMG_1", "IMG_2"), phone.uploadedNames())
        assertFalse(photos.controller.state.value is BackupState.JustFinished, "three photos are still waiting")

        // Nothing else wakes Photos: no new photo, no setting, no foreground.
        phone.clock += BackupDrainLease.DEFAULT_TTL_MS
        advanceTimeBy(BackupDrainLease.HAND_OVER_POLL_MS + 1)
        runCurrent()

        phone.assertEveryPhotoUploadedOnce()
        assertEquals(List(5) { "photos" }, phone.uploaders())
        assertEquals(BackupState.JustFinished(uploaded = 5, failed = 0), photos.controller.state.value)
    }

    @Test
    fun aLeaseThatCannotBeRead_isAskedAboutEverLessOften_andListsNoAlbumMeanwhile() = runTest {
        val drive = phone.app(BackupDrainer.DRIVE, backgroundScope)
        // The record cannot be locked or read: every ask is turned away.
        phone.killed += BackupDrainer.DRIVE

        drive.controller.start()
        runCurrent()
        advanceTimeBy(5 * 60_000L)
        runCurrent()

        // 2, 4, 8, 16, 32 s, then a minute apart: nine or so, where every 2 s would be 150.
        assertTrue(phone.asks.getValue(BackupDrainer.DRIVE) in 5..12, "asked ${phone.asks[BackupDrainer.DRIVE]} times in five minutes")
        assertEquals(0, phone.albumListings, "an ask that is turned away lists nothing")

        // The record is readable again: the next ask drains.
        phone.killed -= BackupDrainer.DRIVE
        advanceTimeBy(60_001L)
        runCurrent()
        phone.assertEveryPhotoUploadedOnce()
        assertTrue(phone.albumListings > 0)
    }

    @Test
    fun aDrainThatStoppedPartWay_checksContentAgainWhenItCarriesOn() = runTest {
        // Added by hand in Photos before backup was ever on: same bytes, another folder.
        phone.realm["/Backup/iPhone/Added in Photos/IMG_4"] = phone.hashOf("IMG_4")
        val drive = phone.app(BackupDrainer.DRIVE, backgroundScope)

        // The user turns backup off after two photos, and on again later.
        phone.afterUpload = { name -> if (name == "IMG_2") phone.enabled = false }
        drive.controller.ingestAndAwait()
        assertEquals(listOf("IMG_1", "IMG_2"), phone.uploadedNames())
        phone.enabled = true
        phone.contentChecks = 0
        drive.controller.ingestAndAwait()

        assertTrue(phone.contentChecks > 0, "a drain that stopped short has not checked what is left")
        assertEquals(listOf("IMG_1", "IMG_2", "IMG_3", "IMG_5"), phone.uploadedNames())
    }

    @Test
    fun aPartDrainByTheOtherApp_isFollowedByAContentCheck() = runTest {
        val drive = phone.app(BackupDrainer.DRIVE, backgroundScope)
        drive.controller.ingestAndAwait()
        assertEquals(5, phone.uploads.size)

        // Drive is removed. Two photos are taken; the second was also added by hand in Photos.
        phone.addPhoto()
        phone.addPhoto()
        phone.realm["/Backup/iPhone/Added in Photos/IMG_7"] = phone.hashOf("IMG_7")
        val photos = phone.app(BackupDrainer.PHOTOS, backgroundScope)
        // Photos uploads one, then learns Drive is installed again.
        phone.afterUpload = { name -> if (name == "IMG_6") phone.driveInstalled = true }
        photos.controller.ingestAndAwait()
        assertEquals("IMG_6", phone.uploadedNames().last())

        drive.controller.ingestAndAwait()

        assertFalse("IMG_7" in phone.uploadedNames(), "Drive's cursors were moved by Photos: it checks content")
    }

    @Test
    fun aPhotoBothAppsTouched_isStoredOnce_withTheSkipDuplicatesSettingOff() = runTest {
        // Added by hand in Photos before backup was ever on: same bytes, another folder.
        phone.realm["/Backup/iPhone/Added in Photos/IMG_4"] = phone.hashOf("IMG_4")
        val drive = phone.app(BackupDrainer.DRIVE, backgroundScope)

        drive.controller.ingestAndAwait()

        assertFalse("IMG_4" in phone.uploadedNames(), "the hand-over check does not read the setting")
        assertEquals(listOf("IMG_1", "IMG_2", "IMG_3", "IMG_5"), phone.uploadedNames())
        assertTrue(phone.contentChecks > 0)

        // Its own later drains go by the setting again.
        phone.addPhoto()
        phone.contentChecks = 0
        drive.controller.ingestAndAwait()
        assertEquals(0, phone.contentChecks)
        assertEquals("IMG_6", phone.uploadedNames().last())
    }

    @Test
    fun cursorsAreShared_theAppThatTakesOverDoesNotWalkTheLibraryAgain() = runTest {
        val photos = phone.app(BackupDrainer.PHOTOS, backgroundScope)
        photos.controller.ingestAndAwait()
        assertEquals(5, phone.uploads.size)

        phone.driveInstalled = true
        val drive = phone.app(BackupDrainer.DRIVE, backgroundScope)
        phone.offered.clear()
        phone.addPhoto()
        drive.controller.ingestAndAwait()

        assertEquals(listOf("IMG_6"), phone.offered, "Drive resumed from the cursor Photos wrote")
        phone.assertEveryPhotoUploadedOnce()
    }
}

/** What the two apps share on one iPhone: the library, the realm, the backup rows and the lease. */
private class Phone(photoCount: Int) {
    var clock = 1_000_000L
    var driveInstalled = false
    val lease = InMemoryLeaseStore()

    /** Apps whose process is gone: nothing they do reaches the store any more. */
    val killed = mutableSetOf<BackupDrainer>()

    private var photos = (1..photoCount).map(::photo).toMutableList()

    /** path → content hash. One store, so a row either app wrote is there for the other. */
    val realm = mutableMapOf<String, String>()

    /** Every upload whose bytes were sent: (app, file name). */
    val uploads = mutableListOf<Pair<BackupDrainer, String>>()
    val offered = mutableListOf<String>()

    /** How often each app asked the lease store for anything. */
    val asks = mutableMapOf<BackupDrainer, Int>()
    var albumListings = 0
    var contentChecks = 0

    /** The shared backup switch. */
    var enabled = true
    var afterUpload: (String) -> Unit = {}
    /** A realm that stores a second file of one name beside the first, where today's skips it. */
    var keepsBothOfOneName = false
    private var heldBeforeUpload: Pair<BackupDrainer, CompletableDeferred<Unit>>? = null

    /** [by] waits between taking a file up and starting its upload, until [letUploadsThrough]. */
    fun holdBeforeUpload(by: BackupDrainer) { heldBeforeUpload = by to CompletableDeferred() }

    private val cursors = mutableMapOf<String, String>()
    private var held: Triple<String, BackupDrainer?, CompletableDeferred<Unit>>? = null

    private fun photo(n: Int) = MediaItem(uri = "phasset://$n", fileName = "IMG_$n", addedAtMillis = n.toLong(), cursor = "$n")

    fun addPhoto() { photos += photo(photos.size + 1) }

    fun hashOf(fileName: String) = "hash-of-$fileName"

    fun cursor(): String? = cursors.values.singleOrNull()

    fun uploadedNames() = uploads.map { it.second }

    fun uploaders() = uploads.map { it.first.id }

    /** The upload of [fileName] waits, as a large file would, until [letUploadsThrough]. */
    fun holdUploadOf(fileName: String, by: BackupDrainer? = null) { held = Triple(fileName, by, CompletableDeferred()) }

    fun letUploadsThrough() {
        held?.third?.complete(Unit); held = null
        heldBeforeUpload?.second?.complete(Unit); heldBeforeUpload = null
    }

    fun realmSize() = realm.keys.count { it.startsWith("/Backup/iPhone/All Photos/") }

    fun assertEveryPhotoUploadedOnce() {
        assertEquals(photos.map { it.fileName }, uploadedNames().sorted(), "each photo's bytes were sent exactly once")
        assertEquals(photos.size, realmSize(), "and the realm holds one file per photo")
    }

    fun app(app: BackupDrainer, scope: CoroutineScope): App {
        val preferences = object : BackupPreferences by NoopBackupPreferences {
            override suspend fun readEnabled() = enabled
            override fun observeEnabled() = flowOf(true)
            override fun observeWifiOnly() = flowOf(false)
            override suspend fun readSelectedBuckets() = listOf(BUCKET)
            override suspend fun readWifiOnly() = false
            override suspend fun deviceLabel() = "iPhone"
            override suspend fun cursorDevice() = "device-1"
            override suspend fun readCursors(sourceId: String) = cursors.toMap()
            override suspend fun setCursor(sourceId: String, bucketId: String, cursor: String) {
                if (app !in killed) cursors[bucketId] = cursor
            }
        }
        val provider = object : MediaSourceProvider {
            override suspend fun listBuckets(includeVideo: Boolean): List<MediaBucket> {
                albumListings++
                return listOf(MediaBucket(BUCKET, "All Photos", photos.size))
            }
            override fun observeChanges(watched: Set<String>): Flow<Unit> = emptyFlow()
            override suspend fun listNewItems(bucketId: String, sinceCursor: String?, includeVideo: Boolean) =
                photos.filter { it.cursor.toInt() > (sinceCursor?.toInt() ?: 0) }.also { items -> offered += items.map { it.fileName } }
        }
        val dataPlane = object : BackupDataPlane {
            override suspend fun contentHashOf(uriString: String): String {
                contentChecks++
                return hashOf("IMG_" + uriString.substringAfterLast('/'))
            }

            override suspend fun uploadForBackup(parentPath: String, fileName: String, uriString: String): BackupUploadOutcome {
                // ⚠ As the real upload: the destination is checked first and the row saved last,
                // with the reading, hashing and writing of the bytes in between. Not atomic.
                var path = "$parentPath/$fileName"
                if (path in realm) {
                    if (!keepsBothOfOneName) return BackupUploadOutcome.Skipped
                    path += " (2)"
                }
                held?.takeIf { it.first == fileName && (it.second == null || it.second == app) }?.third?.await()
                realm[path] = hashOf(fileName)
                uploads += app to fileName
                afterUpload(fileName)
                return BackupUploadOutcome.Uploaded
            }

            // The last thing the engine does for a file before it starts the upload.
            override suspend fun ensureBackupDestination(parentPath: String) {
                heldBeforeUpload?.takeIf { it.first == app }?.second?.await()
            }

            override fun storageStatus() = flowOf(StorageStatusModel(hasStorage = true, usedBytes = 0, limitBytes = Long.MAX_VALUE))
        }
        val duplicates = object : DuplicateContentGate {
            // The user's setting is off.
            override suspend fun openForDrain(): DuplicateContentView? = null
            override suspend fun openForHandOver() = DuplicateContentView { hashes -> hashes.filterTo(mutableSetOf()) { it in realm.values } }
        }
        val right = BackupDrainLease(
            app = app,
            store = object : DrainLeaseStore {
                override fun <T> update(change: (DrainLeaseRecord) -> Pair<DrainLeaseRecord, T>): T? {
                    asks[app] = (asks[app] ?: 0) + 1
                    return if (app in killed) null else lease.update(change)
                }
            },
            token = "${app.id}-process",
            now = { clock },
            mayDrain = { app != BackupDrainer.PHOTOS || !driveInstalled },
            // The heartbeat is the app's own timer: a suspended app's does not run.
            heartbeatMs = null,
        )
        val controller = SyncedFolderController(
            preferences = preferences,
            sources = listOf(galleryBackupSource(provider, preferences)),
            dataPlane = dataPlane,
            environment = object : BackupEnvironment {
                override fun network() = BackupNetworkStatus.UNMETERED
                override fun isCharging() = true
                override fun changes(): Flow<Unit> = emptyFlow()
            },
            duplicates = duplicates,
            drainRight = right,
            scope = scope,
        )
        return App(controller, right)
    }

    class App(val controller: SyncedFolderController, val right: BackupDrainRight)

    private companion object {
        const val BUCKET = "phasset.userLibrary"
    }
}
