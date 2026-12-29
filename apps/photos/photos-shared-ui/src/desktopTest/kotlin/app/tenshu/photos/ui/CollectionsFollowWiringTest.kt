package app.tenshu.photos.ui

import app.tenshu.photos.data.MockPhotosRepository
import app.tenshu.photos.data.PhotosRepository
import app.tenshu.photos.di.viewModelsModule
import app.tenshu.photos.ui.screens.collections.CollectionsViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test

/**
 * The Collections view model as the shells' DI builds it follows the repository's library changes
 * (`photos-app.md` §36).
 *
 * ⚠⚠ Only the module can show it: the parameter defaults to `null`, every view-model test passes its
 * own, and without it an open tab goes stale with nothing failing.
 */
class CollectionsFollowWiringTest {

    private val dispatcher = StandardTestDispatcher()

    @BeforeTest fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest fun tearDown() = Dispatchers.resetMain()

    @Test
    fun theOpenTabFollowsTheRepositorysLibraryChanges() = runTest(dispatcher) {
        val changes = MutableSharedFlow<Unit>()
        val repository = object : PhotosRepository by MockPhotosRepository() {
            override fun libraryChanges(): Flow<Unit> = changes
        }
        val koin = koinApplication {
            modules(module { single<PhotosRepository> { repository } }, viewModelsModule())
        }.koin
        val vm = koin.get<CollectionsViewModel>()

        vm.setShown("tab", true)
        testScheduler.runCurrent()

        // ⚠ Real time: the module follows on `Dispatchers.Default`.
        withContext(Dispatchers.Default) { withTimeout(10_000) { changes.subscriptionCount.first { it == 1 } } }
        vm.setShown("tab", false)
        testScheduler.advanceUntilIdle()
        withContext(Dispatchers.Default) { withTimeout(10_000) { changes.subscriptionCount.first { it == 0 } } }
        koin.close()
    }
}
