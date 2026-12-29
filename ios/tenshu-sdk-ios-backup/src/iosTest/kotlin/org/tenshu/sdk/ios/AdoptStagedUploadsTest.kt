package org.tenshu.sdk.ios

import kotlinx.coroutines.runBlocking
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * A removed app's staged uploads, taken over by the app that drains now
 * (`photos-ios-standalone-library.md` §6.4). ⚠ Directories of one process: that the other app is
 * really gone is the caller's to know.
 */
@OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
class AdoptStagedUploadsTest {

    private val root = NSTemporaryDirectory() + "adopt-staged-" + NSUUID().UUIDString
    private val theirs = "$root/upload-staging"
    private val mine = "$root/photos-upload-staging"

    @AfterTest
    fun cleanUp() {
        NSFileManager.defaultManager.removeItemAtPath(root, error = null)
    }

    private fun stage(dir: String, ref: String, bytes: ByteArray) {
        ensureDirectory(dir)
        writeBytesToFile("$dir/$ref", bytes)
    }

    private fun journalOf(dir: String, vararg refs: String) {
        ensureDirectory(dir)
        writeBytesToFile(uploadJournalPath(dir), refs.joinToString("\n").encodeToByteArray())
    }

    @Test
    fun everyUnfinishedChunkMoves_andIsJournalledHere(): Unit = runBlocking {
        stage(theirs, "blob-a", byteArrayOf(1))
        stage(theirs, "blob-b", byteArrayOf(2, 2))
        journalOf(theirs, "blob-a", "blob-b")
        val journal = BackgroundUploadJournal(uploadJournalPath(mine))

        assertEquals(2, adoptStagedUploads(theirs, mine, journal))

        assertEquals(listOf("blob-a", "blob-b"), journal.pendingRefs())
        assertContentEquals(byteArrayOf(2, 2), readBytesFromFile("$mine/blob-b"))
        assertNull(readBytesFromFile("$theirs/blob-a"))
        assertNull(readBytesFromFile(uploadJournalPath(theirs)), "the other journal is gone, so a second call takes nothing")
        assertEquals(0, adoptStagedUploads(theirs, mine, journal))
    }

    @Test
    fun nothingStaged_takesNothing_andMakesNoDirectory(): Unit = runBlocking {
        val journal = BackgroundUploadJournal(uploadJournalPath(mine))

        assertEquals(0, adoptStagedUploads(theirs, mine, journal))

        assertFalse(NSFileManager.defaultManager.fileExistsAtPath(mine))
    }

    @Test
    fun aJournalledRefWhoseChunkIsGone_isNotTaken(): Unit = runBlocking {
        stage(theirs, "blob-a", byteArrayOf(1))
        journalOf(theirs, "blob-a", "blob-acked")
        val journal = BackgroundUploadJournal(uploadJournalPath(mine))

        assertEquals(1, adoptStagedUploads(theirs, mine, journal))

        assertEquals(listOf("blob-a"), journal.pendingRefs())
    }

    @Test
    fun aStopHalfWay_isFinishedByTheNextCall(): Unit = runBlocking {
        // The first chunk was moved and the process ended before the other journal was removed.
        stage(mine, "blob-a", byteArrayOf(1))
        stage(theirs, "blob-b", byteArrayOf(2))
        journalOf(theirs, "blob-a", "blob-b")
        val journal = BackgroundUploadJournal(uploadJournalPath(mine))

        assertEquals(2, adoptStagedUploads(theirs, mine, journal))

        assertEquals(listOf("blob-a", "blob-b"), journal.pendingRefs())
    }

    @Test
    fun aChunkThatCouldNotBeMoved_keepsItsEntryInTheOtherJournal_andIsTakenLater(): Unit = runBlocking {
        stage(theirs, "blob-a", byteArrayOf(1))
        stage(theirs, "blob-b", byteArrayOf(2))
        journalOf(theirs, "blob-a", "blob-b")
        val journal = BackgroundUploadJournal(uploadJournalPath(mine))

        // The disk is full when blob-b's turn comes.
        val taken = adoptStagedUploads(theirs, mine, journal) { from, into ->
            !from.endsWith("blob-b") && NSFileManager.defaultManager.moveItemAtPath(from, toPath = into, error = null)
        }

        assertEquals(1, taken)
        assertEquals(listOf("blob-a"), journal.pendingRefs())
        assertContentEquals(byteArrayOf(2), readBytesFromFile("$theirs/blob-b"), "the chunk is still where it was")
        assertEquals("blob-a\nblob-b", readBytesFromFile(uploadJournalPath(theirs))?.decodeToString(), "and still has its entry")

        adoptStagedUploads(theirs, mine, journal)

        assertEquals(listOf("blob-a", "blob-b"), journal.pendingRefs())
        assertNull(readBytesFromFile(uploadJournalPath(theirs)))
    }

    @Test
    fun aRefThatIsAPath_isNeverFollowed(): Unit = runBlocking {
        stage(root, "outside", byteArrayOf(9))
        journalOf(theirs, "../outside", "journal")
        val journal = BackgroundUploadJournal(uploadJournalPath(mine))

        assertEquals(0, adoptStagedUploads(theirs, mine, journal))

        assertContentEquals(byteArrayOf(9), readBytesFromFile("$root/outside"))
    }
}
