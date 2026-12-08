package app.tenshu.drive.ui.common.details

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.tenshu.drive.data.NoopSyncRulesPreferences
import app.tenshu.drive.data.OfflinePreferences
import app.tenshu.drive.ui.FakeFilesRepository
import app.tenshu.ui.theme.TenshuTheme
import app.tenshu.drive.composeVmTest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FileActionsBottomSheetTest {

    // FileActionsViewModel only touches the repository on delete; the
    // "Details & Activity" path under test never calls it.
    private val repo = FakeFilesRepository { _, _, _ -> error("unused") }

    private val offlinePrefs = object : OfflinePreferences {
        override fun observe(): Flow<List<String>> = flowOf(emptyList())
        override suspend fun setOffline(paths: List<String>) = Unit
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun detailsAndActivityRoutesPathToOnDetailsRequested() = composeVmTest { vms ->
        var detailsPath: String? = null
        var completed = false

        setContent {
            TenshuTheme {
                FileActionsBottomSheet(
                    viewModel = vms.own(FileActionsViewModel(repo, offlinePrefs, NoopSyncRulesPreferences, "/resume.pdf", isFolder = false)),
                    onActionCompleted = { completed = true },
                    onMoveRequested = {},
                    onRenameRequested = {},
                    onDetailsRequested = { detailsPath = it },
                )
            }
        }

        onNodeWithText("Details & Activity").performClick()

        assertEquals("/resume.pdf", detailsPath)
        assertTrue(completed, "sheet should dismiss after navigating to details")
    }

    // §11 (drive-manage-access-ux.md): a folder has ONE sharing row, *Share*, and it
    // navigates to the access screen — the separate *Manage access* row is gone.
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun shareRoutesPathToTheAccessScreen() = composeVmTest { vms ->
        var managePath: String? = null
        var completed = false

        setContent {
            TenshuTheme {
                FileActionsBottomSheet(
                    viewModel = vms.own(FileActionsViewModel(repo, offlinePrefs, NoopSyncRulesPreferences, "/Photos", isFolder = true)),
                    onActionCompleted = { completed = true },
                    onMoveRequested = {},
                    onRenameRequested = {},
                    onDetailsRequested = {},
                    onManageAccessRequested = { managePath = it },
                )
            }
        }

        onNodeWithText("Manage access").assertDoesNotExist()
        onNodeWithText("Share").performClick()

        assertEquals("/Photos", managePath)
        assertTrue(completed, "sheet should dismiss after navigating to the access screen")
    }

    // Drive has no trash and no undo: Delete opens a confirmation naming the folder and its
    // contents, deletes nothing until it is confirmed, and keeps the sheet up to host it.
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun deleteAsksBeforeDeletingAFolder() = composeVmTest { vms ->
        val deleting = FakeFilesRepository()
        var completed = false

        setContent {
            TenshuTheme {
                FileActionsBottomSheet(
                    viewModel = vms.own(FileActionsViewModel(deleting, offlinePrefs, NoopSyncRulesPreferences, "/Projects", isFolder = true)),
                    onActionCompleted = { completed = true },
                    onMoveRequested = {},
                    onRenameRequested = {},
                    onDetailsRequested = {},
                )
            }
        }

        onNodeWithText("Delete").performClick()
        waitForIdle()

        onNodeWithText("Delete \"Projects\"?").assertExists()
        onNodeWithText("The folder and everything in it will be deleted. This cannot be undone.").assertExists()
        assertTrue(deleting.deleteFileCalls.isEmpty(), "nothing may be deleted while the dialog is up")
        assertFalse(completed, "the sheet must stay up to host the dialog")

        // The row and the dialog's button both read "Delete"; the dialog's is the last one.
        val deletes = onAllNodesWithText("Delete")
        deletes[deletes.fetchSemanticsNodes().size - 1].performClick()
        waitForIdle()

        assertEquals(listOf("/Projects"), deleting.deleteFileCalls)
        assertTrue(completed, "the sheet closes once the delete is confirmed")
    }
}
