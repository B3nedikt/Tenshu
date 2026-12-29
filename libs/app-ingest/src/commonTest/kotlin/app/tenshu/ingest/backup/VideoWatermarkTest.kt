package app.tenshu.ingest.backup

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * Videos have a watermark of their own (`VideoWatermarks`, `drive-synced-folders.md` open-Q4).
 *
 * What that has to give: turning videos on offers the videos older than the newest photo
 * backed up, reads no photo again, changes no cursor (so a drain that is running, here or in
 * another app, cannot undo it), and uploads nothing twice.
 *
 * ⚠ Every case runs with the skip-duplicates setting **on**, so that "not read again" is
 * observable: with it on, an item the drain is offered is read to be hashed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VideoWatermarkTest {

    @Test
    fun turningVideosOn_offersTheOlderVideos_andReadsNoPhotoAgain() = runTest {
        val device = Device()
        val app = device.controller(backgroundScope)
        app.ingestAndAwait()
        assertEquals(listOf("P1", "P3", "P5"), device.uploads, "videos are off: photos only")
        assertEquals("5", device.cursors["$GALLERY_SOURCE_ID/$BUCKET"])

        device.read.clear()
        device.prefs.setVideos(true)
        app.ingestAndAwait()

        assertEquals(listOf("P1", "P3", "P5", "V2", "V4"), device.uploads, "both videos are older than the photo watermark")
        assertEquals(listOf("V2", "V4"), device.read, "no photo was read to be hashed again")
        assertEquals("5", device.cursors["$GALLERY_SOURCE_ID/$BUCKET"], "the photos' watermark is where it was")
        assertEquals("4", device.cursors["${BackupCursors.videoSource(GALLERY_SOURCE_ID)}/$BUCKET"])
    }

    @Test
    fun aSwitchFlippedMidDrain_isNotUndoneByThatDrain_andTheNextOneOffersTheVideos() = runTest {
        val device = Device()
        val app = device.controller(backgroundScope)

        device.holdUploadOf("P3")
        val drain = async { app.ingestAndAwait() }
        runCurrent()
        assertEquals(listOf("P1"), device.uploads, "the drain is mid-file on P3")

        device.prefs.setVideos(true)
        device.letUploadsThrough()
        drain.await()
        // The drain that was running read "videos off" once and keeps to it; its cursor writes
        // go to the photos' watermark, which the switch never touched.
        assertEquals(listOf("P1", "P3", "P5"), device.uploads)
        assertEquals("5", device.cursors["$GALLERY_SOURCE_ID/$BUCKET"])

        device.read.clear()
        app.ingestAndAwait()
        assertEquals(listOf("P1", "P3", "P5", "V2", "V4"), device.uploads)
        assertEquals(listOf("V2", "V4"), device.read)
    }

    @Test
    fun turningVideosOn_startsADrainByItself() = runTest {
        val device = Device()
        val app = device.controller(backgroundScope)
        app.start()
        runCurrent()
        assertEquals(listOf("P1", "P3", "P5"), device.uploads)

        device.prefs.setVideos(true)
        runCurrent()

        assertEquals(listOf("P1", "P3", "P5", "V2", "V4"), device.uploads, "no media event announces videos already there")
    }

    @Test
    fun aSwitchFlippedInOneAppWhileTheOtherDrains_isPickedUpByWhicheverDrainsNext() = runTest {
        val device = Device()
        val turns = OneAtATime()
        val draining = device.controller(backgroundScope, turns.rightFor("photos"))
        val other = device.controller(backgroundScope, turns.rightFor("drive"))

        device.holdUploadOf("P3")
        val drain = async { draining.ingestAndAwait() }
        runCurrent()

        // The user turns videos on in the other app; it asks to drain and is turned away.
        device.prefs.setVideos(true)
        other.ingestAndAwait()
        assertEquals(listOf("P1"), device.uploads)

        device.letUploadsThrough()
        drain.await()
        assertEquals("5", device.cursors["$GALLERY_SOURCE_ID/$BUCKET"], "the first app's cursor writes undo nothing")

        device.read.clear()
        other.ingestAndAwait()
        assertEquals(listOf("P1", "P3", "P5", "V2", "V4"), device.uploads)
        assertEquals(listOf("V2", "V4"), device.read)
    }

    @Test
    fun offAndOnAgain_offersOnlyTheVideosThatArrivedMeanwhile() = runTest {
        val device = Device()
        val app = device.controller(backgroundScope)
        device.prefs.setVideos(true)
        app.ingestAndAwait()
        assertEquals(5, device.uploads.size)

        device.prefs.setVideos(false)
        device.library += item("V6", 6, MediaType.VIDEO)
        device.library += item("P7", 7, MediaType.IMAGE)
        app.ingestAndAwait()
        assertEquals("P7", device.uploads.last(), "videos are off")

        device.read.clear()
        device.prefs.setVideos(true)
        app.ingestAndAwait()

        assertEquals(listOf("V6"), device.read, "the video watermark stayed where the videos had got to")
        assertEquals("V6", device.uploads.last())
        assertEquals(7, device.uploads.size)
    }

    @Test
    fun aVideoThatFails_holdsItsOwnWatermark_andNotThePhotos() = runTest {
        val device = Device()
        device.failing += "V2"
        device.prefs.setVideos(true)
        val app = device.controller(backgroundScope)

        app.ingestAndAwait()

        assertEquals(listOf("P1", "P3", "V4", "P5"), device.uploads)
        assertEquals("5", device.cursors["$GALLERY_SOURCE_ID/$BUCKET"], "photos are not held back by a video")
        assertNull(device.cursors["${BackupCursors.videoSource(GALLERY_SOURCE_ID)}/$BUCKET"], "the failed video is offered again")

        device.failing.clear()
        device.read.clear()
        app.ingestAndAwait()
        assertEquals(listOf("V2", "V4"), device.read, "from the failed video on, and no photo")
        assertEquals(1, device.uploads.count { it == "V2" })
    }

    // ---- a device that turned videos on before they had a watermark of their own ----

    @Test
    fun videosThatWereAlreadyOn_keepTheirPlace_nothingBehindTheSharedWatermarkIsOfferedAgain() = runTest {
        val device = Device()
        device.videos.value = true
        device.mark = VideoWatermarks.SHARED_WITH_PHOTOS
        // One watermark for both kinds, as that device has it: everything up to 4 is backed up.
        device.cursors["$GALLERY_SOURCE_ID/$BUCKET"] = "4"
        device.cursors["$GALLERY_SOURCE_ID/another"] = "9"
        val app = device.controller(backgroundScope)

        app.ingestAndAwait()

        assertEquals(listOf("P5"), device.uploads)
        assertEquals(listOf("P5"), device.read, "V2 and V4 were handled under the shared watermark")
        assertEquals(VideoWatermarks.OWN, device.mark)
        val videoSource = BackupCursors.videoSource(GALLERY_SOURCE_ID)
        assertEquals("4", device.cursors["$videoSource/$BUCKET"])
        assertEquals("9", device.cursors["$videoSource/another"], "every bucket's, selected or not")
    }

    @Test
    fun anUnreadableMark_leavesVideosAlone_ratherThanGuess() = runTest {
        val device = Device()
        device.videos.value = true
        device.mark = VideoWatermarks.UNREADABLE
        val app = device.controller(backgroundScope)

        app.ingestAndAwait()
        assertEquals(listOf("P1", "P3", "P5"), device.uploads)
        assertNull(device.cursors["${BackupCursors.videoSource(GALLERY_SOURCE_ID)}/$BUCKET"])

        device.mark = VideoWatermarks.OWN
        app.ingestAndAwait()
        assertEquals(listOf("P1", "P3", "P5", "V2", "V4"), device.uploads)
    }

    // ---- the size limit ----

    @Test
    fun aVideoLargerThanTheSourceTakes_isNeitherReadNorUploaded_andTheSummarySaysSo() = runTest {
        val device = Device()
        device.sized("V2", 501)
        device.sized("V4", 500)
        device.prefs.setVideos(true)
        val app = device.controller(backgroundScope, maxVideoBytes = 500)
        app.start()
        runCurrent()

        assertEquals(listOf("P1", "P3", "V4", "P5"), device.uploads, "at the limit is within it")
        assertEquals(false, "V2" in device.read, "not read: reading it is what the limit is for")
        val summary = assertIs<BackupState.JustFinished>(app.state.value)
        assertEquals(1, summary.tooLarge)
        assertEquals(3 + 1, summary.uploaded)
        assertEquals(0, summary.failed)
        // Past it, so that the videos after it are not offered and read again by every drain.
        assertEquals("4", device.cursors["${BackupCursors.videoSource(GALLERY_SOURCE_ID)}/$BUCKET"])
    }

    @Test
    fun aVideoOfUnknownSize_isAttempted() = runTest {
        val device = Device()
        device.prefs.setVideos(true)
        val app = device.controller(backgroundScope, maxVideoBytes = 500)

        app.ingestAndAwait()

        assertEquals(listOf("P1", "V2", "P3", "V4", "P5"), device.uploads)
    }

    /**
     * The size was not known, so the video was read, and the read gave up at the limit. ⚠ Left
     * as a failure it held the videos' watermark, and every drain read it to the limit again.
     */
    @Test
    fun aVideoWhoseReadGaveUpAtTheLimit_isLeftOutLikeOneKnownToBeTooLarge_andNotReadAgain() = runTest {
        val device = Device()
        device.unreadable += "V2"
        device.overLimit += "V2"
        device.prefs.setVideos(true)
        val app = device.controller(backgroundScope, maxVideoBytes = 500)
        app.start()
        runCurrent()

        assertEquals(listOf("P1", "P3", "V4", "P5"), device.uploads)
        assertEquals(1, device.read.count { it == "V2" }, "read once to be hashed, and not again to be uploaded")
        val summary = assertIs<BackupState.JustFinished>(app.state.value)
        assertEquals(1, summary.tooLarge)
        assertEquals(0, summary.failed, "left out, not failed")
        assertEquals("4", device.cursors["${BackupCursors.videoSource(GALLERY_SOURCE_ID)}/$BUCKET"])

        device.read.clear()
        app.ingestAndAwait()
        assertEquals(emptyList(), device.read, "the watermark is past it")
    }

    @Test
    fun aVideoThatCouldNotBeRead_forAnotherReason_isStillAFailure() = runTest {
        val device = Device()
        device.unreadable += "V2"
        device.prefs.setVideos(true)
        val app = device.controller(backgroundScope, maxVideoBytes = 500)
        app.start()
        runCurrent()

        val summary = assertIs<BackupState.JustFinished>(app.state.value)
        assertEquals(0, summary.tooLarge)
        assertEquals(1, summary.failed)
        assertNull(device.cursors["${BackupCursors.videoSource(GALLERY_SOURCE_ID)}/$BUCKET"])
    }

    /** ⚠ The op's own reason is an error id; the cause the source knows is what the summary carries. */
    @Test
    fun anItemTheDeviceHasNoRoomFor_isAFailureWithThatCause_andIsTriedAgain() = runTest {
        val device = Device()
        device.failing += "V2"
        device.noRoom += "V2"
        device.prefs.setVideos(true)
        val app = device.controller(backgroundScope)
        app.start()
        runCurrent()

        val summary = assertIs<BackupState.JustFinished>(app.state.value)
        assertEquals(1, summary.failed)
        assertEquals(BackupFailureKind.NOT_ENOUGH_DEVICE_SPACE, summary.failureKind)
        assertNull(summary.failureReason)
        assertNull(device.cursors["${BackupCursors.videoSource(GALLERY_SOURCE_ID)}/$BUCKET"], "not passed over: room may be made")
    }

    /** A video whose read gave up at the limit is left out, whatever else the source says of it. */
    @Test
    fun tooLarge_winsOverNoRoom() = runTest {
        val device = Device()
        device.unreadable += "V2"
        device.overLimit += "V2"
        device.noRoom += "V2"
        device.prefs.setVideos(true)
        val app = device.controller(backgroundScope, maxVideoBytes = 500)
        app.start()
        runCurrent()

        val summary = assertIs<BackupState.JustFinished>(app.state.value)
        assertEquals(1, summary.tooLarge)
        assertEquals(0, summary.failed)
    }

    @Test
    fun anItemThatFailsForAnotherReason_doesNotClaimTheDeviceIsFull() = runTest {
        val device = Device()
        device.failing += "V2"
        device.prefs.setVideos(true)
        val app = device.controller(backgroundScope)
        app.start()
        runCurrent()

        val summary = assertIs<BackupState.JustFinished>(app.state.value)
        assertNull(summary.failureKind)
        assertEquals("cannot be read", summary.failureReason)
    }

    /**
     * ⚠ Videos turned on late are the older items, so they come before every new photo: one
     * streak for both kinds let five videos that keep failing end the bucket ahead of the photos,
     * on every drain.
     */
    @Test
    fun videosThatKeepFailing_stopTheVideosOfTheBucket_andNotThePhotosBehindThem() = runTest {
        val device = Device()
        device.library.clear()
        for (n in 1..7) device.library += item("V$n", n, MediaType.VIDEO)
        device.library += item("P8", 8, MediaType.IMAGE)
        device.library += item("P9", 9, MediaType.IMAGE)
        device.failing += (1..7).map { "V$it" }
        device.prefs.setVideos(true)
        val app = device.controller(backgroundScope)
        app.start()
        runCurrent()

        assertEquals(listOf("P8", "P9"), device.uploads)
        assertEquals("9", device.cursors["$GALLERY_SOURCE_ID/$BUCKET"])
        assertEquals(
            (1..MAX_CONSECUTIVE_BUCKET_FAILURES).map { "V$it" },
            device.read.filter { it.startsWith("V") },
            "the videos after the fifth are not tried in this drain",
        )
        assertEquals(MAX_CONSECUTIVE_BUCKET_FAILURES, assertIs<BackupState.JustFinished>(app.state.value).failed)
    }

    // ---- a limit that went up: the videos the lower one left out sit behind the watermark ----

    @Test
    fun whenTheLimitGoesUp_theVideosItLeftOut_areOfferedOnce_andNoOtherVideoIsReadAgain() = runTest {
        val device = Device()
        device.sized("V2", 501)
        device.sized("V4", 400)
        device.prefs.setVideos(true)
        device.controller(backgroundScope, maxVideoBytes = 500).ingestAndAwait()
        assertEquals(listOf("P1", "P3", "V4", "P5"), device.uploads)
        val videoCursor = "${BackupCursors.videoSource(GALLERY_SOURCE_ID)}/$BUCKET"
        assertEquals("4", device.cursors[videoCursor])

        device.read.clear()
        val raised = device.controller(backgroundScope, maxVideoBytes = 1_000, formerMaxVideoBytes = 500)
        raised.ingestAndAwait()

        assertEquals("V2", device.uploads.last(), "the video the old limit left out")
        assertEquals(listOf("V2"), device.read, "and no video that was within it")
        assertEquals("4", device.cursors[videoCursor], "the watermark is not moved back to it")
        assertEquals(1_000L, device.limitOffered)

        device.read.clear()
        raised.ingestAndAwait()
        assertEquals(emptyList(), device.read, "offered once")
        assertEquals(1, device.uploads.count { it == "V2" })
    }

    @Test
    fun aLeftOutVideoThatFails_staysOwed_andHoldsNoWatermark() = runTest {
        val device = Device()
        device.sized("V2", 501)
        device.prefs.setVideos(true)
        device.controller(backgroundScope, maxVideoBytes = 500).ingestAndAwait()

        device.failing += "V2"
        device.library += item("V6", 6, MediaType.VIDEO)
        val raised = device.controller(backgroundScope, maxVideoBytes = 1_000, formerMaxVideoBytes = 500)
        raised.ingestAndAwait()

        assertEquals("V6", device.uploads.last())
        val videoCursor = "${BackupCursors.videoSource(GALLERY_SOURCE_ID)}/$BUCKET"
        assertEquals("6", device.cursors[videoCursor], "a video behind the watermark does not hold it")
        assertEquals(0L, device.limitOffered, "still owed")

        device.failing.clear()
        device.read.clear()
        raised.ingestAndAwait()
        assertEquals(listOf("V2"), device.read, "the owed one alone")
        assertEquals("V2", device.uploads.last())
        assertEquals(1_000L, device.limitOffered)
    }

    @Test
    fun leftOutVideosThatKeepFailing_doNotStopTheNewVideos_andTheOnesDealtWithAreNotReadAgain() = runTest {
        val device = Device()
        val large = (10..15).map { "L$it" }
        large.forEach { name -> device.library += item(name, name.drop(1).toInt(), MediaType.VIDEO).copy(sizeBytes = 600) }
        device.prefs.setVideos(true)
        device.controller(backgroundScope, maxVideoBytes = 500).ingestAndAwait()
        assertEquals(false, device.uploads.any { it in large })

        device.failing += large.drop(1)
        device.library += item("V20", 20, MediaType.VIDEO)
        val raised = device.controller(backgroundScope, maxVideoBytes = 1_000, formerMaxVideoBytes = 500)
        raised.ingestAndAwait()

        assertEquals(true, "V20" in device.uploads, "five failures behind the watermark end no streak")
        assertEquals(true, "L10" in device.uploads)
        assertEquals(0L, device.limitOffered)

        device.read.clear()
        raised.ingestAndAwait()
        assertEquals(false, "L10" in device.read, "dealt with: not read again while the others are owed")

        device.failing.clear()
        raised.ingestAndAwait()
        assertEquals(1_000L, device.limitOffered)
        assertEquals(emptySet(), device.offeredAgain)
    }

    @Test
    fun aLimitThatWentUp_withNothingLeftOut_isRecordedByADrainThatFindsNothing() = runTest {
        val device = Device()
        device.prefs.setVideos(true)
        device.controller(backgroundScope, maxVideoBytes = 500).ingestAndAwait()

        device.controller(backgroundScope, maxVideoBytes = 1_000, formerMaxVideoBytes = 500).ingestAndAwait()

        assertEquals(1_000L, device.limitOffered)
    }

    @Test
    fun aSourceWhoseLimitNeverChanged_offersNothingBehindTheWatermark() = runTest {
        val device = Device()
        device.sized("V2", 501)
        device.prefs.setVideos(true)
        val app = device.controller(backgroundScope, maxVideoBytes = 500)
        app.ingestAndAwait()
        device.read.clear()

        app.ingestAndAwait()

        assertEquals(emptyList(), device.read)
        assertEquals(0L, device.limitOffered)
    }

    @Test
    fun aLargePhoto_isNotSubjectToTheVideoLimit() = runTest {
        val device = Device()
        device.sized("P3", 9_999)
        val app = device.controller(backgroundScope, maxVideoBytes = 500)

        app.ingestAndAwait()

        assertEquals(listOf("P1", "P3", "P5"), device.uploads)
    }
}

private const val BUCKET = "library"

private fun item(name: String, cursor: Int, type: MediaType) = MediaItem(
    uri = "asset/$name",
    fileName = name,
    addedAtMillis = cursor.toLong(),
    cursor = cursor.toString(),
    type = type,
)

/** One app at a time drains, as under the iPhone's lease; the other is turned away. */
private class OneAtATime {
    private var holder: String? = null

    fun rightFor(app: String) = object : BackupDrainRight {
        override suspend fun acquire(): DrainGrant =
            if (holder == null || holder == app) DrainGrant.Granted(handOver = false).also { holder = app }
            else DrainGrant.Denied(retryAfterMs = null)
        override suspend fun stillHeld() = holder == app
        override suspend fun holds() = holder == app
        override suspend fun renew() = Unit
        override suspend fun release(completed: Boolean) { if (holder == app) holder = null }
    }
}

/** A library of photos and videos interleaved in time, and the backup rows a device stores. */
private class Device {
    val library = mutableListOf(
        item("P1", 1, MediaType.IMAGE),
        item("V2", 2, MediaType.VIDEO),
        item("P3", 3, MediaType.IMAGE),
        item("V4", 4, MediaType.VIDEO),
        item("P5", 5, MediaType.IMAGE),
    )

    fun sized(fileName: String, bytes: Long) {
        val at = library.indexOfFirst { it.fileName == fileName }
        library[at] = library[at].copy(sizeBytes = bytes)
    }

    val videos = MutableStateFlow(false)
    var mark = VideoWatermarks.OWN
    /** As the stored row reads: its default, zero, until it is written. */
    var limitOffered: Long = 0
    var offeredAgain = setOf<String>()

    /** `"$sourceId/$bucketId"` → cursor, as the stored blob keys them. */
    val cursors = mutableMapOf<String, String>()

    /** File names whose bytes were sent, in order. */
    val uploads = mutableListOf<String>()

    /** File names whose bytes were read to be hashed. */
    val read = mutableListOf<String>()
    val failing = mutableSetOf<String>()

    /** File names whose bytes cannot be read at all: no hash, and the upload fails. */
    val unreadable = mutableSetOf<String>()

    /** File names whose read gave up at the size limit, as the source reports it afterwards. */
    val overLimit = mutableSetOf<String>()
    val noRoom = mutableSetOf<String>()
    private val realm = mutableSetOf<String>()
    private var held: Pair<String, CompletableDeferred<Unit>>? = null

    fun holdUploadOf(fileName: String) { held = fileName to CompletableDeferred() }
    fun letUploadsThrough() { held?.second?.complete(Unit); held = null }

    val prefs = object : BackupPreferences by NoopBackupPreferences {
        override fun observeEnabled() = flowOf(true)
        override suspend fun readEnabled() = true
        override fun observeSelectedBuckets() = flowOf(listOf(BUCKET))
        override suspend fun readSelectedBuckets() = listOf(BUCKET)
        override suspend fun deviceLabel() = "iPhone"
        override suspend fun cursorDevice() = "device-1"
        override fun observeVideos(): Flow<Boolean> = videos
        override suspend fun readVideos() = videos.value

        // As `TenshuBackupPreferences`: the mark first, then the switch.
        override suspend fun setVideos(enabled: Boolean) {
            if (enabled && !videos.value) setVideoWatermarksOwn()
            videos.value = enabled
        }
        override suspend fun videoWatermarks() = mark
        override suspend fun setVideoWatermarksOwn() { mark = VideoWatermarks.OWN }
        override suspend fun videoLimitOffered(): Long? = limitOffered
        override suspend fun setVideoLimitOffered(bytes: Long) { limitOffered = bytes }
        override suspend fun videosOfferedAgain() = offeredAgain
        override suspend fun setVideosOfferedAgain(uris: Set<String>) { offeredAgain = uris.toSet() }
        override suspend fun readCursors(sourceId: String): Map<String, String> =
            BackupCursors.forSource(cursors, sourceId)
        override suspend fun setCursor(sourceId: String, bucketId: String, cursor: String) {
            cursors[BackupCursors.key(sourceId, bucketId)] = cursor
        }
    }

    private val provider = object : MediaSourceProvider {
        override suspend fun listBuckets(includeVideo: Boolean) = listOf(MediaBucket(BUCKET, "All Photos", library.size))
        override fun observeChanges(watched: Set<String>): Flow<Unit> = emptyFlow()
        override suspend fun listNewItems(bucketId: String, sinceCursor: String?, includeVideo: Boolean) =
            library.filter { (includeVideo || it.type == MediaType.IMAGE) && it.cursor.toInt() > (sinceCursor?.toInt() ?: 0) }
    }

    private val dataPlane = object : BackupDataPlane {
        override suspend fun contentHashOf(uriString: String): String? {
            read += uriString.substringAfterLast('/')
            return "hash-of-$uriString".takeIf { uriString.substringAfterLast('/') !in unreadable }
        }

        override suspend fun uploadForBackup(parentPath: String, fileName: String, uriString: String): BackupUploadOutcome {
            if (fileName in unreadable) read += fileName
            if (fileName in failing || fileName in unreadable) return BackupUploadOutcome.Failed("cannot be read")
            held?.takeIf { it.first == fileName }?.second?.await()
            realm += "hash-of-$uriString"
            uploads += fileName
            return BackupUploadOutcome.Uploaded
        }

        override suspend fun ensureBackupDestination(parentPath: String) = Unit
        override fun storageStatus() = flowOf(StorageStatusModel(hasStorage = true, usedBytes = 0, limitBytes = Long.MAX_VALUE))
    }

    /** The skip-duplicates setting is on: a candidate is read, hashed and asked about. */
    private val duplicates = object : DuplicateContentGate {
        override suspend fun openForDrain() = DuplicateContentView { hashes -> hashes.filterTo(mutableSetOf()) { it in realm } }
        override suspend fun openForHandOver() = openForDrain()
    }

    fun controller(
        scope: CoroutineScope,
        right: BackupDrainRight = BackupDrainRight.Unshared,
        maxVideoBytes: Long? = null,
        formerMaxVideoBytes: Long? = null,
    ) = SyncedFolderController(
        preferences = prefs,
        sources = listOf(
            galleryBackupSource(
                provider,
                prefs,
                maxVideoBytes = maxVideoBytes,
                formerMaxVideoBytes = formerMaxVideoBytes,
                foundTooLarge = { it.substringAfterLast('/') in overLimit },
                shortOfDeviceSpace = { it.substringAfterLast('/') in noRoom },
            ),
        ),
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
}
