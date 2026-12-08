package app.tenshu.drive.integration

import app.tenshu.drive.data.FilesRepository
import app.tenshu.drive.data.RepositoryError
import app.tenshu.drive.data.RepositoryResult
import app.tenshu.drive.integration.utils.AppIntegrationKoin
import app.tenshu.drive.integration.utils.startAppIntegrationKoin
import app.tenshu.drive.ui.common.createfolder.CreateFolderDialogViewModel
import app.tenshu.drive.ui.common.rename.RenameFileDialogViewModel
import app.tenshu.drive.ui.screens.movepicker.MovePickerViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `.` and `..` over the real proxy chain: the op's refusal reaches the repository as
 * [RepositoryError.InvalidName], and each dialog reports the name as it is typed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DotSegmentNamesIntegrationTest {

    private lateinit var filesRepository: FilesRepository
    private lateinit var appKoin: AppIntegrationKoin
    private val scheduler = TestCoroutineScheduler()

    @Before
    fun setup() {
        Dispatchers.setMain(StandardTestDispatcher(scheduler))
        appKoin = startAppIntegrationKoin(clientId = "app.tenshu.drive.test")
        filesRepository = appKoin.get()
    }

    @After
    fun tearDown() {
        appKoin.stop()
        Dispatchers.resetMain()
    }

    private fun assertInvalidName(result: RepositoryResult<*>) {
        assertEquals(RepositoryError.InvalidName, (result as? RepositoryResult.Error)?.error, "got $result")
    }

    @Test
    fun theRepositoryNamesTheRefusalOfARename() = runBlocking {
        filesRepository.uploadFile(uriString = "mock://a.jpg", parentPath = "/", fileName = "a.jpg")

        assertInvalidName(filesRepository.renameFile("/a.jpg", ".."))
        assertInvalidName(filesRepository.renameFile("/a.jpg", "."))
    }

    @Test
    fun theRepositoryNamesTheRefusalOfACreateFolder() = runBlocking {
        assertInvalidName(filesRepository.createFolder("/.."))
        assertInvalidName(filesRepository.createFolder("/."))
    }

    @Test
    fun theRepositoryNamesTheRefusalOfAMoveIntoADotSegmentFolder() = runBlocking {
        filesRepository.uploadFile(uriString = "mock://a.jpg", parentPath = "/", fileName = "a.jpg")

        assertInvalidName(filesRepository.moveFile("/a.jpg", "/docs/.."))
    }

    @Test
    fun theRenameDialogRefusesADotSegmentAsTyped() {
        val vm = RenameFileDialogViewModel(filesRepository, "/a.jpg")
        for (name in listOf(".", "..", "x\\..\\y")) {
            vm.onNewNameChanged(name)

            assertEquals(RenameFileDialogViewModel.ERROR_NAME_IS_RESERVED, vm.uiState.value.errorMessage, name)
            assertFalse(vm.uiState.value.canRename, name)
        }

        // A name that merely contains dots is an ordinary name.
        for (name in listOf("...", ".hidden", "a..b", "b.jpg")) {
            vm.onNewNameChanged(name)

            assertNull(vm.uiState.value.errorMessage, name)
            assertTrue(vm.uiState.value.canRename, name)
        }
    }

    /**
     * A clean name can still be refused: the row's PARENT may be a stored dot-segment folder, so
     * the target carries the segment even though the typed name does not.
     */
    @Test
    fun eachDialogNamesARefusalFromTheOp() {
        val refusing = object : FilesRepository by filesRepository {
            override suspend fun renameFile(path: String, newName: String) =
                RepositoryResult.Error(RepositoryError.InvalidName)

            override suspend fun createFolder(path: String) =
                RepositoryResult.Error(RepositoryError.InvalidName)

            override suspend fun moveFile(sourcePath: String, destinationFolderPath: String) =
                RepositoryResult.Error(RepositoryError.InvalidName)
        }

        val rename = RenameFileDialogViewModel(refusing, "/../a.jpg")
        rename.onNewNameChanged("b.jpg")
        rename.renameFile()
        val create = CreateFolderDialogViewModel(refusing, "/..")
        create.onFolderNameChanged("docs")
        create.createFolder()
        val move = MovePickerViewModel(refusing, "/..", "/docs")
        move.move()
        scheduler.advanceUntilIdle()

        assertEquals(RenameFileDialogViewModel.ERROR_NAME_IS_RESERVED, rename.uiState.value.errorMessage)
        assertEquals(CreateFolderDialogViewModel.ERROR_NAME_IS_RESERVED, create.uiState.value.errorMessage)
        assertEquals(MovePickerViewModel.ERROR_NAME_IS_RESERVED, move.uiState.value.errorMessage)
    }

    @Test
    fun theCreateFolderDialogRefusesADotSegmentAsTyped() {
        val vm = CreateFolderDialogViewModel(filesRepository, "/docs")
        for (name in listOf(".", "..", "x\\..\\y")) {
            vm.onFolderNameChanged(name)

            assertEquals(CreateFolderDialogViewModel.ERROR_NAME_IS_RESERVED, vm.uiState.value.errorMessage, name)
            assertFalse(vm.uiState.value.canCreate, name)
        }

        for (name in listOf("...", ".hidden", "a..b")) {
            vm.onFolderNameChanged(name)

            assertNull(vm.uiState.value.errorMessage, name)
            assertTrue(vm.uiState.value.canCreate, name)
        }
    }
}
