package app.tenshu.control.ui.screens.models

import app.tenshu.control.inference.DocumentIndexSource
import app.tenshu.control.inference.DocumentIndexStanding
import app.tenshu.control.inference.IndexPassPosition
import app.tenshu.control.inference.LastDocumentPass
import app.tenshu.control.inference.ModelsAvailability
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.tenshu.inference.InferenceCapability
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [DocumentSearchRepository] (`drive-content-search.md` §22): the document switch alone, driven by
 * the Models screen's own [ModelsViewModel] — so the screen that holds it on iOS keeps the write
 * order the Models screen keeps.
 */
class DocumentSearchRepositoryTest {

    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)

    @After fun tearDown() = Dispatchers.resetMain()

    private class Consents : ModelsConsents {
        val stored = MutableStateFlow(listOf(CapabilityConsent(InferenceCapability.TEXT_IN_DOCUMENTS)))
        val writes = mutableListOf<String>()
        override fun consents(): Flow<List<CapabilityConsent>> = stored
        override suspend fun setRealmConsent(capability: InferenceCapability, allowed: Boolean): Boolean {
            writes += "realm=$allowed"
            stored.value = stored.value.map { if (it.capability == capability) it.copy(realm = allowed) else it }
            return true
        }
        override suspend fun setDeviceConsent(capability: InferenceCapability, allowed: Boolean): Boolean {
            writes += "device=$allowed"
            stored.value = stored.value.map { if (it.capability == capability) it.copy(device = allowed) else it }
            return true
        }
    }

    private class Index(override val indexedHere: Boolean = true, override val readsTextInImages: Boolean = false) : DocumentIndexSource {
        override val progress = MutableStateFlow<IndexPassPosition?>(null)
        override val lastPass = MutableStateFlow<LastDocumentPass?>(null)
        override suspend fun standing() = DocumentIndexStanding(searchable = 4, passCompleted = true)
    }

    private class Pause : IndexingPause {
        val state = MutableStateFlow(false)
        override fun paused(): Flow<Boolean> = state
        override suspend fun set(paused: Boolean) { state.value = paused }
    }

    private fun repository(
        consents: Consents = Consents(),
        index: DocumentIndexSource = Index(),
        pause: Pause = Pause(),
        start: suspend () -> IndexStartOutcome = { IndexStartOutcome.Started },
    ) = DocumentSearchRepository(consents, index, pause, start)

    /**
     * CS5-D22: the scans switch after the document one wherever this graph has an index, and whether
     * this phone reads them itself said apart: without an engine it finds the text others read.
     */
    @Test
    fun theScansSwitch_isOfferedWhereverThereIsAnIndex_andSaysWhetherItReadsHere() {
        val both = listOf(InferenceCapability.TEXT_IN_DOCUMENTS, InferenceCapability.TEXT_IN_IMAGES)
        val reads = repository(index = Index(readsTextInImages = true)).capabilities
        assertEquals(both, reads.features)
        assertTrue(reads.readsTextInImagesHere)
        val finds = repository(index = Index()).capabilities
        assertEquals(both, finds.features, "no engine here: the switch is what lets it find the text others read")
        assertFalse(finds.readsTextInImagesHere)
        assertEquals(
            listOf(InferenceCapability.TEXT_IN_DOCUMENTS),
            repository(index = Index(indexedHere = false, readsTextInImages = true)).capabilities.features,
            "no index here, nothing to read scans into",
        )
    }

    @Test
    fun itOffersTheDocumentSwitchAlone_andNoModelOrPhotoSection() = runTest(dispatcher) {
        val vm = ModelsViewModel(repository(), forTheModelsScreen = false)
        advanceUntilIdle()

        val state = vm.uiState.value
        // CS5-D22: and the scans switch inside it, which every index offers.
        assertEquals(listOf(InferenceCapability.TEXT_IN_DOCUMENTS, InferenceCapability.TEXT_IN_IMAGES), state.capabilities.features)
        assertEquals(false, state.capabilities.indexing, "the photo pass's section is not this screen's")
        assertEquals(false, state.capabilities.otherDevices)
        assertTrue(state.availability is ModelsAvailability.NotOffered, "a list that ended would read as not connected")
    }

    /** ⚠⚠ The Models screen's order: on writes the realm first, off clears this device first. */
    @Test
    fun theSwitchWritesInTheModelsScreensOrder() = runTest(dispatcher) {
        val consents = Consents()
        val vm = ModelsViewModel(repository(consents = consents), forTheModelsScreen = false)
        advanceUntilIdle()

        vm.setRealmConsent(InferenceCapability.TEXT_IN_DOCUMENTS, true)
        advanceUntilIdle()
        vm.setRealmConsent(InferenceCapability.TEXT_IN_DOCUMENTS, false)
        advanceUntilIdle()

        assertEquals(listOf("realm=true", "device=true", "device=false", "realm=false"), consents.writes)
    }

    @Test
    fun theStatusIsTheIndexInThisProcess_andNoneWhereThereIsNoIndex() = runTest(dispatcher) {
        val withIndex = ModelsViewModel(repository(), forTheModelsScreen = false)
        val without = ModelsViewModel(repository(index = Index(indexedHere = false)), forTheModelsScreen = false)
        advanceUntilIdle()

        assertEquals(4, withIndex.uiState.value.documentIndexing?.searchable)
        assertNull(without.uiState.value.documentIndexing, "no index, no status and no Index now")
    }

    @Test
    fun indexNow_isTheDocumentPass_andSaysWhatCameBack() = runTest(dispatcher) {
        var asked = 0
        var answer = IndexStartOutcome.Started
        val vm = ModelsViewModel(repository(start = { asked++; answer }), forTheModelsScreen = false)
        advanceUntilIdle()

        vm.indexDocumentsNow()
        advanceUntilIdle()
        assertEquals(1, asked)
        assertEquals(ModelsMessage.DocumentIndexingStarted, vm.uiState.value.message)

        answer = IndexStartOutcome.Paused
        vm.indexDocumentsNow()
        advanceUntilIdle()
        assertEquals(ModelsMessage.IndexPaused, vm.uiState.value.message)
    }

    /** ⚠ The one pause stops the document pass too, so a paused phone resumes from here. */
    @Test
    fun thePauseIsTheDevicesOne() = runTest(dispatcher) {
        val pause = Pause().apply { state.value = true }
        val vm = ModelsViewModel(repository(pause = pause), forTheModelsScreen = false)
        advanceUntilIdle()
        assertEquals(true, vm.uiState.value.indexingPaused)

        vm.setIndexingPaused(false)
        advanceUntilIdle()
        assertEquals(false, pause.state.value)
    }
}
