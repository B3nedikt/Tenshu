package app.tenshu.drive.ui.common.createfolder

import app.tenshu.drive.data.FilesRepository
import app.tenshu.drive.data.RepositoryError
import app.tenshu.drive.data.RepositoryResult
import app.tenshu.drive.ui.FakeFilesRepository
import org.tenshu.viewmodel.test.vmTest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The move picker opens the folder a create made, so the path it reports has to be the real one. */
@OptIn(ExperimentalCoroutinesApi::class)
class CreateFolderCreatedPathTest {

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private fun repoWhereTaken(vararg taken: String): FilesRepository =
        object : FilesRepository by FakeFilesRepository() {
            override suspend fun createFolder(path: String): RepositoryResult<Unit> =
                if (path in taken) RepositoryResult.Error(RepositoryError.AlreadyExists)
                else RepositoryResult.Success(Unit)
        }

    @Test
    fun aCreatedFolder_reportsItsPath() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val vm = vms.own(CreateFolderDialogViewModel(repoWhereTaken(), "/photos"))

        vm.onFolderNameChanged("2024")
        vm.createFolder()
        advanceUntilIdle()

        assertEquals("/photos/2024", vm.uiState.value.createdPath)
    }

    @Test
    fun keepBoth_reportsTheNumberedNameItActuallyMade() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val vm = vms.own(CreateFolderDialogViewModel(repoWhereTaken("/2024", "/2024 (1)"), "/"))

        vm.onFolderNameChanged("2024")
        vm.createFolder()
        advanceUntilIdle()
        vm.keepBoth()
        advanceUntilIdle()

        assertEquals("/2024 (2)", vm.uiState.value.createdPath)
    }

    @Test
    fun consumeCreated_startsTheNextOpeningEmpty() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val vm = vms.own(CreateFolderDialogViewModel(repoWhereTaken(), "/photos"))

        vm.onFolderNameChanged("2024")
        vm.createFolder()
        advanceUntilIdle()
        vm.consumeCreated()

        assertEquals(CreateFolderDialogUiState(), vm.uiState.value)
    }
}
