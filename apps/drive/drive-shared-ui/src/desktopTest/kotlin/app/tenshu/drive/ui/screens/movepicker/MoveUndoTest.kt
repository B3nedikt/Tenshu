package app.tenshu.drive.ui.screens.movepicker

import app.tenshu.drive.data.RepositoryError
import app.tenshu.drive.data.RepositoryResult
import app.tenshu.drive.ui.FakeFilesRepository
import org.tenshu.viewmodel.test.vmTest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class MoveUndoTest {

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun aCompletedMove_recordsWhereEachItemWentAndWhereItCameFrom() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val vm = vms.own(
            MovePickerViewModel(
                FakeFilesRepository(),
                sourcePaths = listOf("/photos/cat.jpg", "/docs/a.pdf"),
                folderPath = "/",
            )
        )

        vm.move()
        advanceUntilIdle()

        assertEquals(
            MovedBatch(
                items = listOf(MovedItem("/cat.jpg", "/photos"), MovedItem("/a.pdf", "/docs")),
                destinationFolder = "/",
            ),
            vm.uiState.value.movedBatch,
        )
    }

    @Test
    fun aMoveThatFailed_offersNothingToUndo() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository(moveResult = RepositoryResult.Error(RepositoryError.AlreadyExists))
        val vm = vms.own(MovePickerViewModel(repo, sourcePath = "/photos/cat.jpg", folderPath = "/archive"))

        vm.move()
        advanceUntilIdle()

        assertNull(vm.uiState.value.movedBatch)
    }

    @Test
    fun undo_movesEveryItemBackToTheFolderItCameFrom() = runTest {
        val repo = FakeFilesRepository()
        val batch = MovedBatch(
            items = listOf(MovedItem("/archive/cat.jpg", "/photos"), MovedItem("/archive/a.pdf", "/")),
            destinationFolder = "/archive",
        )

        val failed = repo.undoMove(batch)

        assertEquals(0, failed)
        assertEquals(listOf("/archive/cat.jpg" to "/photos", "/archive/a.pdf" to "/"), repo.moveCalls)
    }

    @Test
    fun undo_aRefusedItemStaysButTheRestStillGoBack() = runTest {
        val repo = FakeFilesRepository(
            moveResultFor = { source, _ ->
                if (source == "/archive/cat.jpg") RepositoryResult.Error(RepositoryError.AlreadyExists)
                else RepositoryResult.Success(Unit)
            },
        )
        val batch = MovedBatch(
            items = listOf(MovedItem("/archive/cat.jpg", "/photos"), MovedItem("/archive/a.pdf", "/")),
            destinationFolder = "/archive",
        )

        val failed = repo.undoMove(batch)

        assertEquals(1, failed)
        assertEquals(2, repo.moveCalls.size)
    }

    @Test
    fun undoViewModel_reportsHowManyItemsCouldNotGoBack() = vmTest { vms ->
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repo = FakeFilesRepository(moveResult = RepositoryResult.Error(RepositoryError.AlreadyExists))
        val vm = vms.own(MoveUndoViewModel(repo))

        vm.undo(MovedBatch(listOf(MovedItem("/archive/cat.jpg", "/photos")), "/archive"))
        advanceUntilIdle()

        assertEquals(1, vm.undoFailures.value)
        vm.undoFailureShown()
        assertNull(vm.undoFailures.value)
    }

    @Test
    fun batchNames_rootHasNoNameAndABatchHasNoSingleName() {
        val batch = MovedBatch(listOf(MovedItem("/a.txt", "/x"), MovedItem("/b.txt", "/x")), "/")
        assertEquals("", batch.destinationName)
        assertNull(batch.singleName)
        assertEquals("cat.jpg", MovedBatch(listOf(MovedItem("/p/cat.jpg", "/")), "/p").singleName)
        assertEquals("p", MovedBatch(listOf(MovedItem("/p/cat.jpg", "/")), "/p").destinationName)
    }
}
