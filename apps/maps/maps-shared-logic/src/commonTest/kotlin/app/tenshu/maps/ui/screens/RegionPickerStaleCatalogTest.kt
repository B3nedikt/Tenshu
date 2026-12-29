package app.tenshu.maps.ui.screens

import app.tenshu.maps.data.RegionRepository
import app.tenshu.maps.data.RegionsRead
import app.tenshu.maps.ui.screens.regions.RegionPickerMessage
import app.tenshu.maps.ui.screens.regions.RegionPickerViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.tenshu.viewmodel.test.vmTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What the picker may say about the catalogue. "The list could not be read" has to outlive the
 * one-shot message that announces it, and has to go when a read works; and while a read is in
 * flight an empty list is not yet "there are no regions".
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RegionPickerStaleCatalogTest {

    /** Answers each read with what the test hands it, when the test hands it. */
    private class Scripted : RegionRepository {
        var next = CompletableDeferred<RegionsRead>()
        override suspend fun regions(): RegionsRead = next.await().also { next = CompletableDeferred() }
        override suspend fun download(regionId: String): Boolean = false
        override suspend fun delete(regionId: String) {}
    }

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun aFailedReadStaysSaidUntilAReadWorks() = vmTest { vms ->
        val repo = Scripted()
        val vm = vms.own(RegionPickerViewModel(repo))
        assertTrue(vm.uiState.value.refreshing, "the first read is in flight")

        repo.next.complete(RegionsRead.Unavailable("offline"))
        assertTrue(vm.uiState.value.catalogStale)
        assertFalse(vm.uiState.value.refreshing)
        assertEquals(RegionPickerMessage.CatalogUnavailable, vm.uiState.value.message)

        // Showing the message once must not unsay the failure.
        vm.consumeMessage()
        assertNull(vm.uiState.value.message)
        assertTrue(vm.uiState.value.catalogStale)

        // A retry is in flight: still stale, and marked so the empty list is not read as an answer.
        vm.refresh()
        assertTrue(vm.uiState.value.refreshing)
        assertTrue(vm.uiState.value.catalogStale)

        repo.next.complete(RegionsRead.Regions(emptyList()))
        assertFalse(vm.uiState.value.catalogStale)
        assertFalse(vm.uiState.value.refreshing)
    }
}
