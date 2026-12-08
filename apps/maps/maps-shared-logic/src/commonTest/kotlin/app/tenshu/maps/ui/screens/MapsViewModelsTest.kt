package app.tenshu.maps.ui.screens

import app.tenshu.maps.data.RegionsRead
import app.tenshu.maps.data.MockPlaceRepository
import org.tenshu.viewmodel.test.vmTest
import app.tenshu.maps.data.RegionRepository
import app.tenshu.maps.model.RegionItem
import app.tenshu.maps.ui.screens.detail.PlaceDetailUiState
import app.tenshu.maps.ui.screens.detail.PlaceDetailViewModel
import app.tenshu.maps.ui.screens.places.MapsTab
import app.tenshu.maps.ui.screens.places.PlacesViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class MapsViewModelsTest {

    private val repo = MockPlaceRepository()

    /** No installed regions → the detail's regionBundlePath stays null (bundled demo basemap). */
    private val regions = object : RegionRepository {
        override suspend fun regions(): RegionsRead = RegionsRead.Regions(emptyList())
        override suspend fun download(regionId: String): Boolean = false
        override suspend fun delete(regionId: String) {}
    }

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun places_seedsTabsAndSections() = vmTest { vms ->
        val vm = vms.own(PlacesViewModel(repo))
        val s = vm.uiState.value
        assertEquals(MapsTab.Yours, s.tab)
        assertEquals(3, s.yours.size)
        assertEquals(5, s.saved.size)
        assertEquals(4, s.recommended.size)
        assertEquals(3, s.savedLists.size)
    }

    /** A repository whose places and reachability the test sets. */
    private class EmptyPlaces(reachable: Boolean?) : app.tenshu.maps.data.PlaceRepository {
        val places = kotlinx.coroutines.flow.MutableSharedFlow<List<app.tenshu.maps.model.Place>>(replay = 1)
        private val reach = kotlinx.coroutines.flow.MutableStateFlow(reachable)
        override fun places() = places
        override fun savedLists() = kotlinx.coroutines.flow.flowOf(emptyList<app.tenshu.maps.model.SavedList>())
        override suspend fun place(id: String): app.tenshu.maps.model.Place? = null
        override suspend fun setSaved(id: String, saved: Boolean) = Unit
        override fun controlReachable(): kotlinx.coroutines.flow.StateFlow<Boolean?> = reach
    }

    /** An empty tab may say "no places yet" only after a read reached Control and came back empty. */
    @Test
    fun places_emptyIsReal_onlyAfterAReachableRead() = vmTest { vms ->
        val notLoaded = EmptyPlaces(reachable = true)
        assertFalse(vms.own(PlacesViewModel(notLoaded)).uiState.value.emptyIsReal, "before the first read")

        val unreachable = EmptyPlaces(reachable = false).also { it.places.tryEmit(emptyList()) }
        assertFalse(vms.own(PlacesViewModel(unreachable)).uiState.value.emptyIsReal, "read folded to empty")

        val realm = EmptyPlaces(reachable = true).also { it.places.tryEmit(emptyList()) }
        assertTrue(vms.own(PlacesViewModel(realm)).uiState.value.emptyIsReal, "a real empty realm")
    }

    @Test
    fun places_selectTab() = vmTest { vms ->
        val vm = vms.own(PlacesViewModel(repo))
        vm.selectTab(MapsTab.ForYou)
        assertEquals(MapsTab.ForYou, vm.uiState.value.tab)
    }

    @Test
    fun places_setSaved_updatesDerivedLists() = vmTest { vms ->
        val vm = vms.own(PlacesViewModel(repo))
        assertFalse(vm.uiState.value.recommended.first { it.id == "padaria" }.saved)
        vm.setSaved("padaria", true)
        assertTrue(vm.uiState.value.recommended.first { it.id == "padaria" }.saved)
    }

    @Test
    fun detail_loads_andNotFound() = vmTest { vms ->
        val aurora = vms.own(PlaceDetailViewModel(repo, regions, "aurora")).uiState.value
        assertIs<PlaceDetailUiState.Loaded>(aurora)
        assertEquals("Café Aurora", aurora.place.name)
        assertEquals(4, aurora.place.recentVisits.size)

        assertIs<PlaceDetailUiState.NotFound>(
            vms.own(PlaceDetailViewModel(repo, regions, "nope")).uiState.value,
        )
    }

    @Test
    fun detail_setSaved_reflectsLive() = vmTest { vms ->
        val vm = vms.own(PlaceDetailViewModel(repo, regions, "padaria"))
        assertFalse((vm.uiState.value as PlaceDetailUiState.Loaded).place.saved)
        vm.setSaved(true)
        assertTrue((vm.uiState.value as PlaceDetailUiState.Loaded).place.saved)
    }
}
