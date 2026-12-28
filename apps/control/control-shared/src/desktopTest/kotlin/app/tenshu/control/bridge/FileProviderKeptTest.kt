package app.tenshu.control.bridge

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What Finder's *Keep Downloaded* covers, and what it survives (desktop-macos-integration.md §5c). */
class FileProviderKeptTest {

    private val ids = FileProviderIds()
    private val kept = FileProviderKept()

    @Test
    fun aKeptFolderCoversEverythingUnderIt_andNothingBesideIt() {
        val trip = ids.idFor("/Trip")
        ids.idFor("/Trip/day1/a.jpg")
        ids.idFor("/Trip2/b.jpg")
        kept.keep(trip, ids)

        assertEquals(FileProviderKept.KEPT_SELF, kept.stateOf("/Trip", ids))
        assertEquals(FileProviderKept.KEPT_BY_FOLDER, kept.stateOf("/Trip/day1", ids))
        assertEquals(FileProviderKept.KEPT_BY_FOLDER, kept.stateOf("/Trip/day1/a.jpg", ids))
        // A name that only starts the same is not under it.
        assertNull(kept.stateOf("/Trip2/b.jpg", ids))
        assertNull(kept.stateOf("/", ids))
    }

    @Test
    fun aKeptItemFollowsARename() {
        val file = ids.idFor("/a.txt")
        kept.keep(file, ids)
        ids.moved("/a.txt", "/docs/b.txt")

        assertEquals(FileProviderKept.KEPT_SELF, kept.stateOf("/docs/b.txt", ids))
        assertNull(kept.stateOf("/a.txt", ids))
    }

    @Test
    fun releasingAFolderReleasesWhatWasChosenUnderIt_butNotTheFolderAbove() {
        val top = ids.idFor("/top")
        val inner = ids.idFor("/top/inner")
        val file = ids.idFor("/top/inner/a.txt")

        // Chosen under a folder that is then released: gone with it.
        kept.keep(file, ids)
        kept.release(inner, ids)
        assertNull(kept.stateOf("/top/inner/a.txt", ids))

        // Releasing something a kept folder covers changes nothing: the folder is what keeps it.
        kept.keep(top, ids)
        kept.release(file, ids)
        assertEquals(FileProviderKept.KEPT_BY_FOLDER, kept.stateOf("/top/inner/a.txt", ids))
    }

    @Test
    fun keepingAFolderAbsorbsTheChoicesUnderIt() {
        val folder = ids.idFor("/top")
        val file = ids.idFor("/top/a.txt")
        kept.keep(file, ids)
        kept.keep(folder, ids)
        // Released as one: the file was not left behind as a choice of its own.
        kept.release(folder, ids)
        assertNull(kept.stateOf("/top/a.txt", ids))
    }

    @Test
    fun aRetiredIdentifierIsForgotten_soANewFileAtThatPathIsNotKept() {
        val file = ids.idFor("/a.txt")
        kept.keep(file, ids)
        ids.retainOnly(emptySet())
        kept.prune(ids)
        ids.idFor("/a.txt")

        assertNull(kept.stateOf("/a.txt", ids))
    }

    @Test
    fun theChoiceSurvivesARestart() {
        val dir = Files.createTempDirectory("kept").toFile()
        try {
            val journal = File(dir, "ids.tsv")
            val store = File(dir, "kept.txt")
            val firstIds = FileProviderIds(journal)
            FileProviderKept(store).keep(firstIds.idFor("/Trip"), firstIds)

            val restartedIds = FileProviderIds(journal)
            val restarted = FileProviderKept(store)
            assertEquals(FileProviderKept.KEPT_SELF, restarted.stateOf("/Trip", restartedIds))
            assertEquals(FileProviderKept.KEPT_BY_FOLDER, restarted.stateOf("/Trip/a.jpg", restartedIds))

            restarted.release(restartedIds.idFor("/Trip"), restartedIds)
            assertNull(FileProviderKept(store).stateOf("/Trip", FileProviderIds(journal)))
        } finally {
            dir.deleteRecursively()
        }
    }
}
