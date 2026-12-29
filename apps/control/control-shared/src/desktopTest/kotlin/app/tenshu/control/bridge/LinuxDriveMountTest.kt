package app.tenshu.control.bridge

import app.tenshu.control.bridge.LinuxDriveMountHarness.Companion.eventually
import app.tenshu.control.bridge.LinuxDriveWaits.Wait
import app.tenshu.linux.FuseAnswer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.tenshu.core.file.system.createFolder
import org.tenshu.core.file.system.deleteFile
import org.tenshu.core.file.system.replaceFile
import org.tenshu.core.file.system.uploadFile
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * [LinuxDriveMount]'s write rules (`docs/proposals/desktop-linux-file-manager.md` §3.6, §12, §15), driven as the kernel
 * drives them and checked in the realm. See [LinuxDriveMountHarness] for what this cannot show.
 */
class LinuxDriveMountTest {

    private var started: LinuxDriveMountHarness? = null

    private fun harness(
        held: Set<Wait> = setOf(Wait.DELETE_QUIET, Wait.COMMIT_RETRY),
        uploadWatch: LinuxDriveUploadWatch? = null,
        seed: suspend LinuxDriveMountHarness.() -> Unit = {},
    ): LinuxDriveMountHarness = LinuxDriveMountHarness(held, uploadWatch = uploadWatch).also {
        started = it
        runBlocking { it.seed() }
        it.start()
    }

    @AfterTest
    fun tearDown() {
        // Into the test's report: what the mount logged is the first thing a failure here is read against.
        started?.log?.forEach { println(it) }
        started?.close()
    }

    private suspend fun LinuxDriveMountHarness.inRealm(path: String, text: String) {
        val parent = LinuxDriveMountHarness.parentOf(path)
        if (parent != "/" && !inRealm(parent)) realm.createFolder(parent)
        realm.uploadFile(parent, LinuxDriveMountHarness.nameOf(path), text.encodeToByteArray())
    }

    private fun LinuxDriveMountHarness.realmText(path: String) = realmBytes(path).decodeToString()

    private fun LinuxDriveMountHarness.trashedTexts() = trashed().values.map { it.decodeToString() }

    // --- the basic paths: what the harness is trusted by ---------------------------------------------------

    @Test
    fun aNewFile_isUploadedOnceItsWriterClosedIt_andNotBefore() {
        val h = harness(held = setOf(Wait.COMMIT_SETTLE, Wait.DELETE_QUIET, Wait.COMMIT_RETRY))
        val handle = h.create("/note.txt")
        assertEquals(FuseAnswer.Written(5), h.write("/note.txt", handle, 0, "hello".encodeToByteArray()))
        assertEquals(5, h.sizeOf("/note.txt"), "a file being written shows what was written")
        assertEquals(0, h.waits.waiting(Wait.COMMIT_SETTLE), "nothing is uploaded while it is open")
        h.close("/note.txt", handle)

        h.waits.end(Wait.COMMIT_SETTLE)
        eventually("'/note.txt' in the realm") { h.inRealm("/note.txt") }
        assertEquals("hello", h.realmText("/note.txt"))
        assertTrue(h.shows("/note.txt"))
    }

    @Test
    fun anEditOverTheVersionThatWasServed_replacesIt() {
        val h = harness { inRealm("/note.txt", "one") }
        h.cached("/note.txt")
        val reading = h.open("/note.txt")
        assertEquals("one", h.read("/note.txt", reading).decodeToString())
        h.close("/note.txt", reading)

        h.overwrite("/note.txt", "two".encodeToByteArray())

        eventually("the edit in the realm") { h.realmText("/note.txt") == "two" }
        h.settle()
        assertEquals(emptyList(), h.realmPaths().filter { "conflict" in it }, "no conflict copy")
        assertEquals("two", h.realmText("/note.txt"))
    }

    @Test
    fun anEditOverAFileChangedInTheRealmSinceItWasServed_becomesAConflictCopy() {
        val h = harness { inRealm("/note.txt", "one") }
        val reading = h.open("/note.txt")
        h.close("/note.txt", reading)
        val served = h.realmVersion("/note.txt")
        runBlocking { h.realm.replaceFile("/", "note.txt", "theirs".encodeToByteArray()) }
        assertTrue(h.realmVersion("/note.txt") != served, "the realm moved on")

        h.overwrite("/note.txt", "mine".encodeToByteArray())

        eventually("a conflict copy in the realm") { h.realmPaths().any { "(conflict, " in it } }
        val copy = h.realmPaths().single { "(conflict, " in it }
        assertTrue(copy.startsWith("/note (conflict, ") && copy.endsWith(").txt"), copy)
        assertEquals("mine", h.realmText(copy))
        assertEquals("theirs", h.realmText("/note.txt"), "the path keeps the realm's version")
    }

    @Test
    fun aDelete_isHeld_thenMovesTheFileToTheTrash() {
        val h = harness { inRealm("/gone.txt", "kept in the trash") }

        assertEquals(FuseAnswer.Ok, h.unlink("/gone.txt"))

        assertFalse(h.shows("/gone.txt"), "answered and hidden at once")
        assertTrue(h.inRealm("/gone.txt"), "and not carried out inside the hold")
        h.waits.end(Wait.DELETE_QUIET)
        eventually("'/gone.txt' out of its path") { !h.inRealm("/gone.txt") }
        // The listing lags the move.
        eventually("'/gone.txt' listed in the Trash") { h.trashed().size == 1 }
        val trashed = h.trashed()
        assertEquals(1, trashed.size, "$trashed")
        assertTrue(trashed.keys.single().endsWith("-gone.txt"), "${trashed.keys}")
        assertEquals("kept in the trash", trashed.values.single().decodeToString())
    }

    // --- §15.1 -------------------------------------------------------------------------------------------

    /** `rm -rf d && mv d.new d` inside the hold: the deletes held under the old `d` must not reach the new one. */
    @Test
    fun aFolderRemovedAndReplacedInsideTheHold_keepsTheNewFoldersFiles() {
        val h = harness {
            inRealm("/d/a.txt", "old a")
            inRealm("/d/b.txt", "old b")
            inRealm("/d.new/a.txt", "new a")
            inRealm("/d.new/b.txt", "new b")
        }
        assertEquals(FuseAnswer.Ok, h.unlink("/d/a.txt"))
        assertEquals(FuseAnswer.Ok, h.unlink("/d/b.txt"))
        assertEquals(FuseAnswer.Ok, h.rmdir("/d"))

        assertEquals(FuseAnswer.Ok, h.rename("/d.new", "/d"))

        assertEquals(setOf("a.txt", "b.txt"), h.names("/d"), "the new folder's files show at once")
        h.waits.end(Wait.DELETE_QUIET)
        h.settle()
        assertEquals("new a", h.realmText("/d/a.txt"))
        assertEquals("new b", h.realmText("/d/b.txt"))
        assertEquals(setOf("a.txt", "b.txt"), h.names("/d"))
        assertEquals(listOf("old a", "old b"), h.trashedTexts().sorted(), "only the old folder went to the Trash")
    }

    /** A rename of a folder onto one whose files were all just removed: what was in it is in the Trash, not gone. */
    @Test
    fun aFolderRenamedOntoAnEmptiedOneInsideTheHold_sendsWhatWasInItToTheTrash() {
        val h = harness {
            inRealm("/d/a.txt", "d's a")
            inRealm("/d/b.txt", "d's b")
            inRealm("/e/c.txt", "e's c")
        }
        assertEquals(FuseAnswer.Ok, h.unlink("/d/a.txt"))
        assertEquals(FuseAnswer.Ok, h.unlink("/d/b.txt"))

        assertEquals(FuseAnswer.Ok, h.rename("/e", "/d"))

        h.waits.end(Wait.DELETE_QUIET)
        h.settle()
        // The listing lags the moves; what must never happen is that they are not there at all.
        runCatching { eventually("both listed in the Trash", timeoutMillis = 5_000) { h.trashedTexts().size == 2 } }
        assertEquals(listOf("d's a", "d's b"), h.trashedTexts().sorted(), "the removed files can be put back")
        assertEquals("e's c", h.realmText("/d/c.txt"))
        assertEquals(setOf("c.txt"), h.names("/d"))
        assertFalse(h.inRealm("/e"))
    }

    /** Several files closed together: each may be a third of the heap, so one upload's bytes are read at a time. */
    @Test
    fun pendingUploads_holdOneFilesBytesAtATime() {
        val watch = object : LinuxDriveUploadWatch {
            val held = AtomicInteger()
            val most = AtomicInteger()
            val read = CopyOnWriteArrayList<String>()

            override suspend fun read(path: String, bytes: Int) {
                most.accumulateAndGet(held.incrementAndGet(), ::maxOf)
                read += path
                // Long enough for the other uploads, set off at the same moment, to read theirs too if they may.
                delay(200)
            }

            override fun released(path: String) {
                held.decrementAndGet()
            }
        }
        val h = harness(held = setOf(Wait.COMMIT_SETTLE, Wait.DELETE_QUIET, Wait.COMMIT_RETRY), uploadWatch = watch)
        val paths = listOf("/one.bin", "/two.bin", "/three.bin")
        for (path in paths) h.writeNew(path, ByteArray(4096) { 1 })

        h.waits.end(Wait.COMMIT_SETTLE, atLeast = paths.size)

        eventually("all three in the realm") { paths.all(h::inRealm) }
        assertEquals(paths.toSet(), watch.read.toSet())
        assertEquals(1, watch.most.get(), "uploads whose bytes were in the heap at once")
        for (path in paths) assertContentEquals(ByteArray(4096) { 1 }, h.realmBytes(path))
    }

    @Test
    fun theMountIsWritable_andAnswersThroughTheSameCodeAsMounted() {
        val h = harness()
        assertTrue(h.kernel.mounted)
        assertEquals(false, h.kernel.options?.readOnly)
        assertIs<FuseAnswer.Entry>(h.mkdir("/made"))
        eventually("'/made' in the realm") { h.inRealm("/made") }
    }

    // --- §15.2: an upload the realm refuses ----------------------------------------------------------------

    @Test
    fun anUploadThePlanHasNoRoomFor_isHeldWithItsBytes_andGoesOnceThereIsRoom() {
        val h = harness()
        h.plan(limitBytes = 10)
        val bytes = ByteArray(100) { it.toByte() }

        h.writeNew("/big.bin", bytes)

        eventually("the refusal in the log") { h.log.any { "'/big.bin'" in it && "no room" in it } }
        h.settle()
        assertEquals(0, h.waits.waiting(Wait.COMMIT_RETRY), "not tried again by the clock")
        assertEquals(1, h.log.count { "'/big.bin'" in it && "no room" in it }, "said once")
        assertFalse(h.inRealm("/big.bin"))
        assertEquals(LinuxDriveMount.Residency.UNSYNCED, h.mount.statusOf("/big.bin"))
        val reading = h.open("/big.bin")
        assertContentEquals(bytes, h.read("/big.bin", reading), "the edit is still here")
        h.close("/big.bin", reading)

        h.plan(limitBytes = 1 shl 20)
        runBlocking { h.realm.createFolder("/anything") }

        eventually("'/big.bin' in the realm") { h.inRealm("/big.bin") }
        assertContentEquals(bytes, h.realmBytes("/big.bin"))
    }

    @Test
    fun anUploadHeldForRoom_isTriedAtTheNextStart() {
        val h = harness()
        h.plan(limitBytes = 10)
        h.writeNew("/big.bin", ByteArray(100))
        eventually("the refusal in the log") { h.log.any { "'/big.bin'" in it && "no room" in it } }
        h.stop()

        h.plan(limitBytes = 1 shl 20)
        h.start()

        eventually("'/big.bin' in the realm") { h.inRealm("/big.bin") }
    }

    @Test
    fun theMountsFreeSpace_isThePlansWhenThatIsLess() {
        val h = harness()
        val disk = h.mount.statfs().freeBytes
        assertTrue(disk > 600, "the test's disk has room")

        h.plan(limitBytes = 1000, usedBytes = 400)

        assertEquals(600, h.mount.statfs().freeBytes)
    }

    // --- §15.2: an open for writing that never writes ------------------------------------------------------

    @Test
    fun anOpenForWritingThatNeverWrites_leavesNothingALaterSaveIsCheckedAgainst() {
        val h = harness { inRealm("/note.txt", "one") }
        h.close("/note.txt", h.openForWrite("/note.txt"))
        runBlocking { h.realm.replaceFile("/", "note.txt", "theirs".encodeToByteArray()) }
        eventually("the mount shows the other device's version") { h.sizeOf("/note.txt") == 6L }
        h.close("/note.txt", h.open("/note.txt"))

        h.overwrite("/note.txt", "mine".encodeToByteArray())

        eventually("the edit in the realm") { h.realmText("/note.txt") == "mine" }
        h.settle()
        assertEquals(emptyList(), h.realmPaths().filter { "conflict" in it }, "no conflict copy")
    }

    @Test
    fun anOpenForWritingThatNeverWrites_keepsNoBytes_andNoFileAnotherDeviceDeleted() {
        val h = harness { inRealm("/note.txt", "one") }

        h.close("/note.txt", h.openForWrite("/note.txt"))

        eventually("nothing staged") { h.staged() == 0 }
        runBlocking { h.realm.deleteFile("/note.txt") }
        eventually("'/note.txt' gone from the mount") { !h.shows("/note.txt") }
    }

    // --- §15.2: a read through a read-write handle ---------------------------------------------------------

    /** An editor that opens read-write, reads, and saves by temp file and rename: what it read is what it edits. */
    @Test
    fun aSaveOverAFileReadThroughAReadWriteHandle_andChangedSince_becomesAConflictCopy() {
        val h = harness { inRealm("/note.txt", "one") }
        h.cached("/note.txt")
        val editing = h.openForWrite("/note.txt")
        assertEquals("one", h.read("/note.txt", editing).decodeToString())
        runBlocking { h.realm.replaceFile("/", "note.txt", "theirs".encodeToByteArray()) }
        eventually("the mount shows the other device's version") { h.sizeOf("/note.txt") == 6L }

        h.writeNew("/.goutputstream-ABC123", "mine".encodeToByteArray())
        assertEquals(FuseAnswer.Ok, h.rename("/.goutputstream-ABC123", "/note.txt"))
        h.close("/note.txt", editing)

        eventually("a conflict copy in the realm") { h.realmPaths().any { "(conflict, " in it } }
        assertEquals("mine", h.realmText(h.realmPaths().single { "(conflict, " in it }))
        assertEquals("theirs", h.realmText("/note.txt"), "the path keeps the realm's version")
    }

    // --- a temporary name ------------------------------------------------------------------------------------

    @Test
    fun aFileWithATemporaryName_staysHereAcrossARestart_andIsUploadedOnlyUnderARealName() {
        val h = harness()
        h.writeNew("/thesis.part", "chapter one".encodeToByteArray())
        h.settle()
        assertFalse(h.inRealm("/thesis.part"))
        assertEquals(LinuxDriveMount.Residency.UNSYNCED, h.mount.statusOf("/thesis.part"))

        h.stop()
        h.start()

        assertTrue(h.shows("/thesis.part"), "still here after a restart")
        val reading = h.open("/thesis.part")
        assertEquals("chapter one", h.read("/thesis.part", reading).decodeToString())
        h.close("/thesis.part", reading)
        h.settle()
        assertFalse(h.inRealm("/thesis.part"), "and still not uploaded")

        assertEquals(FuseAnswer.Ok, h.rename("/thesis.part", "/thesis.txt"))
        eventually("'/thesis.txt' in the realm") { h.inRealm("/thesis.txt") }
        assertEquals("chapter one", h.realmText("/thesis.txt"))
    }

    @Test
    fun aDeletedTemporaryFile_isGoneAfterARestart() {
        val h = harness()
        h.writeNew("/thesis.part", "chapter one".encodeToByteArray())
        eventually("sealed") { h.log.any { "sealed" in it } || h.staged() == 1 }
        h.settle()

        assertEquals(FuseAnswer.Ok, h.unlink("/thesis.part"))
        h.stop()
        h.start()

        assertFalse(h.shows("/thesis.part"))
        assertEquals(0, h.staged())
    }
}
