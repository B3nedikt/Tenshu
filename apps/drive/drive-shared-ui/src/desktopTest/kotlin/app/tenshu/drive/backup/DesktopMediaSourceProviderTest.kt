package app.tenshu.drive.backup

import app.tenshu.ingest.backup.BackupPreferences
import app.tenshu.ingest.backup.MediaBucket
import app.tenshu.ingest.backup.NoopBackupPreferences
import app.tenshu.ingest.backup.MediaType
import app.tenshu.drive.data.DesktopMediaSourceProvider
import kotlinx.coroutines.test.runTest
import org.tenshu.core.file.CAMERA_RAW_EXTENSIONS
import org.tenshu.core.ingest.SecurityScopedFolderGrant
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** End-to-end desktop source adapter over a temp directory tree. */
class DesktopMediaSourceProviderTest {

    private lateinit var root: File

    @BeforeTest
    fun setUp() {
        root = Files.createTempDirectory("synced-folders-test").toFile()
    }

    @AfterTest
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun write(relative: String, mtime: Long) {
        val file = File(root, relative)
        file.parentFile.mkdirs()
        file.writeText("x")
        file.setLastModified(mtime)
    }

    private fun provider() = DesktopMediaSourceProvider(roots = listOf(root.absolutePath))

    @Test
    fun aGrantedFolder_showsTheCountControlReports() = runTest {
        val bucket = grantedBucket(count = 11)
        assertEquals(11, bucket.itemCount)
        assertTrue(bucket.itemCountKnown)
    }

    @Test
    fun aGrantedFolderControlCannotCount_isUnknown_notZeroItems() = runTest {
        assertFalse(grantedBucket(count = null).itemCountKnown)
    }

    // Control is busy uploading the very folder it is asked to count. One failed count used to
    // throw out of listBuckets, and the screen showed "No folders" for the folder being backed up.
    @Test
    fun aCountThatFails_keepsTheFolder_asUnknown() = runTest {
        val bucket = grantedBucket(countGrantedMedia = { error("Control did not answer") })
        assertEquals("Stock", bucket.displayName)
        assertFalse(bucket.itemCountKnown)
    }

    @Test
    fun aCountThatNeverAnswers_keepsTheFolder_asUnknown() = runTest {
        val bucket = grantedBucket(countGrantedMedia = { kotlinx.coroutines.awaitCancellation() })
        assertFalse(bucket.itemCountKnown)
    }

    private suspend fun grantedBucket(count: Int?): MediaBucket =
        grantedBucket(countGrantedMedia = { count })

    private suspend fun grantedBucket(countGrantedMedia: suspend (String) -> Int?): MediaBucket {
        val grant = SecurityScopedFolderGrant.encode("a".repeat(32), "Stock")
        val preferences = object : BackupPreferences by NoopBackupPreferences {
            override suspend fun readGrantedBuckets() = listOf(grant)
        }
        return DesktopMediaSourceProvider(
            roots = emptyList(),
            preferences = preferences,
            countGrantedMedia = { if (it == grant) countGrantedMedia(it) else null },
        ).listBuckets().single()
    }

    @Test
    fun listBuckets_returnsRootAndSubdirsWithMedia_skipsNonMedia() = runTest {
        write("a.jpg", 1_000)
        write("Camera/b.png", 2_000)
        write("Camera/notes.txt", 3_000)     // non-media → ignored
        write("Empty/.keep", 4_000)          // no media → no bucket

        val buckets = provider().listBuckets().associateBy { it.displayName }

        // The root dir (has a.jpg) and Camera (has b.png) are buckets; Empty is not.
        assertEquals(setOf(root.name, "Camera"), buckets.keys)
        assertEquals(1, buckets.getValue("Camera").itemCount)
        assertTrue(buckets.getValue("Camera").sampleThumbnailUri!!.endsWith("b.png"))
    }

    @Test
    fun listNewItems_respectsCursor_oldestFirst() = runTest {
        write("Camera/one.jpg", 1_000)
        write("Camera/two.jpg", 2_000)
        write("Camera/three.jpg", 3_000)
        val bucketId = File(root, "Camera").absolutePath

        val all = provider().listNewItems(bucketId, sinceCursor = null)
        assertEquals(listOf("one.jpg", "two.jpg", "three.jpg"), all.map { it.fileName })
        assertEquals("1000", all.first().cursor)

        // After processing through mtime 2000, only the newest item remains.
        val after = provider().listNewItems(bucketId, sinceCursor = "2000")
        assertEquals(listOf("three.jpg"), after.map { it.fileName })
    }

    // Backup folders back up camera raw (desktop-windows-port.md §3.13, decision 2), every format
    // on :file-service's list, and both halves of a RAW+JPEG pair.
    @Test
    fun cameraRaw_isBackedUp_asAnImage_bothHalvesOfAPair() = runTest {
        // Whole seconds apart, so a file system with coarse mtimes still orders them.
        write("Camera/IMG_0001.CR3", 1_000)
        write("Camera/IMG_0001.JPG", 2_000)
        write("Camera/DSC_0002.nef", 3_000)
        write("Camera/scan.raw", 4_000)  // `.raw` is not on the list: it names too much else
        val bucketId = File(root, "Camera").absolutePath

        val items = provider().listNewItems(bucketId, null, includeVideo = false)

        assertEquals(listOf("IMG_0001.CR3", "IMG_0001.JPG", "DSC_0002.nef"), items.map { it.fileName })
        assertTrue(items.all { it.type == MediaType.IMAGE })
        assertEquals(3, provider().listBuckets().single { it.displayName == "Camera" }.itemCount)
    }

    @Test
    fun everyListedCameraRawExtension_isBackedUp() = runTest {
        CAMERA_RAW_EXTENSIONS.forEachIndexed { i, ext -> write("Raw/p$i.$ext", 1_000L + i * 1_000L) }
        val bucketId = File(root, "Raw").absolutePath

        assertEquals(CAMERA_RAW_EXTENSIONS.size, provider().listNewItems(bucketId, null).size)
    }

    @Test
    fun listNewItems_excludesVideoUnlessOptedIn() = runTest {
        write("Camera/clip.mp4", 1_000)
        write("Camera/pic.jpg", 2_000)
        val bucketId = File(root, "Camera").absolutePath

        assertEquals(listOf("pic.jpg"), provider().listNewItems(bucketId, null, includeVideo = false).map { it.fileName })

        val withVideo = provider().listNewItems(bucketId, null, includeVideo = true)
        assertEquals(listOf("clip.mp4", "pic.jpg"), withVideo.map { it.fileName })
        assertEquals(MediaType.VIDEO, withVideo.first { it.fileName == "clip.mp4" }.type)
    }
}
