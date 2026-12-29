package app.tenshu.control.bridge

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Linux mount's held deletes (`desktop-linux-file-manager.md` §3.6): what is carried out, and against what. */
class LinuxDriveHeldDeletesTest {

    /** `rm -rf build`: the files, then the folder. */
    private fun removedFolder() = LinuxDriveHeldDeletes().apply {
        hold("/build/a", isFolder = false)
        hold("/build/sub/b", isFolder = false)
        hold("/build/sub", isFolder = true)
        hold("/build", isFolder = true)
    }

    @Test
    fun aRemovedFolderMovesWhole() {
        val held = removedFolder()
        held.hold("/other.txt", isFolder = false)
        assertEquals(listOf("/build" to true, "/other.txt" to false), held.takeAll())
        assertTrue(held.isEmpty, "taken, nothing is held")
        assertEquals(emptyList(), held.takeAll())
    }

    @Test
    fun aSiblingWithTheSamePrefixIsNotUnderTheFolder() {
        val held = LinuxDriveHeldDeletes()
        held.hold("/build", isFolder = true)
        held.hold("/build2/a", isFolder = false)
        assertEquals(listOf("/build" to true, "/build2/a" to false), held.takeAll())
    }

    /**
     * `rm -rf build && mv build.new build`: the rename carries out the delete held at `/build` first. What was held
     * under it went with the folder; left held, those deletes were later carried out against the NEW folder's
     * same-named files, which landed in the Trash.
     */
    @Test
    fun aFolderTakenAtItsPath_takesTheDeletesHeldUnderItAlong() {
        val held = removedFolder()
        held.hold("/keep.txt", isFolder = false)
        assertEquals(true, held.takeAt("/build"))
        assertEquals(listOf("/keep.txt" to false), held.takeAll(), "nothing under the replaced folder is left to carry out")
    }

    @Test
    fun aFileTakenAtItsPath_takesOnlyItself() {
        val held = LinuxDriveHeldDeletes()
        held.hold("/d/a", isFolder = false)
        held.hold("/d/a2", isFolder = false)
        assertEquals(false, held.takeAt("/d/a"))
        assertNull(held.takeAt("/d/a"), "taken once")
        assertNull(held.takeAt("/d"), "its folder was never removed")
        assertEquals(listOf("/d/a2" to false), held.takeAll())
    }

    /**
     * Every file in `d` removed, then a rename over the now empty-looking `d`: the folder goes to the Trash whole, with the files whose
     * deletes were still held.
     */
    @Test
    fun aFolderThatLeftWhole_forgetsWhatWasHeldUnderIt() {
        val held = LinuxDriveHeldDeletes()
        held.hold("/d/a", isFolder = false)
        held.hold("/d/sub", isFolder = true)
        held.hold("/dd/a", isFolder = false)
        held.forgetUnder("/d")
        assertEquals(listOf("/dd/a" to false), held.takeAll())
    }

    @Test
    fun aDeleteHeldUnderAFolderThatMoves_followsIt() {
        val held = LinuxDriveHeldDeletes()
        held.hold("/old/a", isFolder = false)
        held.hold("/old", isFolder = true)
        held.hold("/older/a", isFolder = false)
        held.move("/old", "/new")
        assertEquals(listOf("/older/a" to false, "/new" to true), held.takeAll())
    }
}
