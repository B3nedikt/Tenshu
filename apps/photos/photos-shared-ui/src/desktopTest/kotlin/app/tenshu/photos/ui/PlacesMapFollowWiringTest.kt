package app.tenshu.photos.ui

import app.tenshu.photos.data.MockPhotosRepository
import app.tenshu.photos.data.OffCallerPhotosRepository
import app.tenshu.photos.data.PhotosRepository
import app.tenshu.photos.di.viewModelsModule
import app.tenshu.photos.model.Photo
import app.tenshu.photos.ui.screens.places.PlacesMapViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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
import kotlin.test.assertSame

/**
 * The places map as the shells' DI builds it follows the library. ⚠⚠ Only the module can show it: the
 * parameter defaults to `null`, and without it an open map keeps the photographs it opened on.
 */
class PlacesMapFollowWiringTest {

    private val dispatcher = StandardTestDispatcher()

    @BeforeTest fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest fun tearDown() = Dispatchers.resetMain()

    private class Library(val revision: MutableStateFlow<Long> = MutableStateFlow(0L)) : PhotosRepository by MockPhotosRepository() {
        @Volatile var photos = emptyList<Photo>()
        override fun mediaRevision(): StateFlow<Long> = revision
        override suspend fun allMediaRead(): List<Photo> = photos
    }

    @Test
    fun theOpenMapReadsAgainWhenTheLibraryMoves() = runTest(dispatcher) {
        val library = Library()
        val koin = koinApplication {
            modules(module { single<PhotosRepository> { library } }, viewModelsModule())
        }.koin
        val vm = koin.get<PlacesMapViewModel>()
        // ⚠ Real time: the module works on `Dispatchers.Default`.
        withContext(Dispatchers.Default) {
            withTimeout(10_000) {
                vm.state.first { !it.loading }
                library.photos = listOf(Photo("/a.jpg", 1L, isVideo = false, latE7 = 1L, lngE7 = 1L))
                library.revision.value = 1
                vm.state.first { it.libraryCount == 1 }
            }
        }
        koin.close()
    }

    /** iOS wraps its repository: a member that wrapper forgets answers the interface's `null`. */
    @Test
    fun theOffCallerWrapperPassesTheRevisionOn() {
        val library = Library()
        assertSame(library.revision, OffCallerPhotosRepository(library, Dispatchers.Default).mediaRevision())
    }
}
