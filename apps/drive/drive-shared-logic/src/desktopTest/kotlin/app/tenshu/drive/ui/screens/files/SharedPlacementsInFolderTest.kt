package app.tenshu.drive.ui.screens.files

import app.tenshu.drive.data.SharedFolderModel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** `drive-shared-placements.md` §4.1/§4.8: which folder draws a placement. */
class SharedPlacementsInFolderTest {

    private val top = SharedFolderModel("r1", "Trip", "/")
    private val inWork = SharedFolderModel("r2", "Budget", "/Work")
    private val orphan = SharedFolderModel("r3", "Old", "/Gone")

    @Test
    fun aFolderShowsThePlacementsWhoseParentItIs() = runTest {
        assertEquals(listOf(inWork), placementsShownIn("/Work/", listOf(top, inWork, orphan)) { setOf("/Work") })
    }

    @Test
    fun theTopLevel_alsoShowsAPlacementWhoseFolderIsGone() = runTest {
        assertEquals(
            listOf(top, orphan.copy(parentPath = "/")),
            placementsShownIn("/", listOf(top, inWork, orphan)) { setOf("/Work") },
            "an orphan is drawn at the top level and renamed or moved from there",
        )
    }

    @Test
    fun unknownParents_areNotGuessedIntoTheTopLevel() = runTest {
        assertEquals(listOf(top), placementsShownIn("/", listOf(top, inWork, orphan)) { null })
    }
}
