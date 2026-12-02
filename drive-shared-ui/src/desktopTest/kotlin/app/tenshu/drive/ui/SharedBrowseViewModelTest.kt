package app.tenshu.drive.ui

import app.tenshu.drive.data.SharedFolderEntry
import app.tenshu.drive.ui.screens.shared.SharedBrowseViewModel
import org.tenshu.viewmodel.test.vmTest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.tenshu.core.file.shared.SharedFile
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Phase 3d.2b (`docs/proposals/drive-shared-realm-file-model.md` §6): the
 * shared-realm browse VM lists a realm's `SharedFile` tree, unwraps the lone
 * realm-root wrapper folder (3d.2b-i). Opening a file is `FilePreviewViewModelTest`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SharedBrowseViewModelTest {

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private val realm = "realm-1"

    @Test
    fun realmRoot_unwrapsTheLoneWrapperFolder_andTitlesWithItsName() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        // Realm root holds the single wrapper "Holiday"; its contents nest under it.
        val repo = FakeFilesRepository(
            browseResults = mapOf(
                SharedFile.ROOT_PARENT to listOf(
                    SharedFolderEntry(fileId = "wrap", name = "Holiday", isFolder = true),
                ),
                "wrap" to listOf(
                    SharedFolderEntry(fileId = "f1", name = "beach.jpg", isFolder = false),
                    SharedFolderEntry(fileId = "d1", name = "sub", isFolder = true),
                ),
            ),
        )
        val vm = vms.own(SharedBrowseViewModel(realm, SharedFile.ROOT_PARENT, initialTitle = "Holiday", filesRepository = repo))
        advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals("Holiday", state.title, "title comes from the wrapper folder's name")
        assertEquals(
            setOf("beach.jpg", "sub"),
            state.entries.map { it.name }.toSet(),
            "the root browse drills straight into the wrapper's contents",
        )
        assertTrue(!state.loading && !state.error)
        // Two reads: the root (one wrapper) then the unwrap into it.
        assertEquals(listOf(realm to SharedFile.ROOT_PARENT, realm to "wrap"), repo.browseCalls)
    }

    @Test
    fun subfolder_listsVerbatim_withoutUnwrapping() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository(
            browseResults = mapOf(
                "sub" to listOf(SharedFolderEntry(fileId = "f2", name = "notes.txt", isFolder = false)),
            ),
        )
        // A non-root parent never unwraps, even if it has a single folder child.
        val vm = vms.own(SharedBrowseViewModel(realm, "sub", initialTitle = "sub", filesRepository = repo))
        advanceUntilIdle()

        assertEquals(listOf("notes.txt"), vm.uiState.value.entries.map { it.name })
        assertEquals(listOf(realm to "sub"), repo.browseCalls, "no unwrap drill for a nested folder")
    }

    /** ⚠⚠ SL-8's D10: the owner's new rows show in an open listing without reopening it. */
    @Test
    fun anOpenListing_picksUpNewRows() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository(
            browseResults = mapOf("d1" to listOf(SharedFolderEntry(fileId = "f1", name = "a.txt", isFolder = false))),
        )
        val vm = vms.own(SharedBrowseViewModel(realm, "d1", initialTitle = "sub", filesRepository = repo))
        advanceUntilIdle()
        val screen = backgroundScope.launch { vm.watchWhileShown() }

        repo.browseResults = mapOf(
            "d1" to listOf(
                SharedFolderEntry(fileId = "f1", name = "a.txt", isFolder = false),
                SharedFolderEntry(fileId = "f2", name = "b.txt", isFolder = false),
            ),
        )
        testScheduler.advanceTimeBy(SharedBrowseViewModel.RECHECK_MS + 1)
        testScheduler.runCurrent()

        assertEquals(setOf("a.txt", "b.txt"), vm.uiState.value.entries.map { it.name }.toSet())
        screen.cancel()
    }
}
