package org.tenshu.sdk.ios

import app.tenshu.control.inference.DocumentIndexSource
import app.tenshu.control.inference.DocumentIndexStanding
import app.tenshu.control.inference.IndexPassPosition
import app.tenshu.control.inference.LastDocumentPass
import app.tenshu.control.ui.screens.models.CapabilityConsent
import app.tenshu.control.ui.screens.models.DocumentIndexingState
import app.tenshu.control.ui.screens.models.DocumentSearchCapabilities
import app.tenshu.control.ui.screens.models.DocumentSearchRepository
import app.tenshu.control.ui.screens.models.IndexStartOutcome
import app.tenshu.control.ui.screens.models.IndexingPause
import app.tenshu.control.ui.screens.models.ModelsConsents
import app.tenshu.control.ui.screens.models.ModelsViewModel
import app.tenshu.control.ui.screens.models.ModelsMessage
import app.tenshu.control.ui.screens.models.ModelsUiState
import app.tenshu.control.ui.screens.models.ModelsCapabilities
import app.tenshu.control.ui.screens.models.documentSearchCapabilities
import app.tenshu.drive.data.DocumentTextHit
import app.tenshu.drive.data.DocumentTextResult
import app.tenshu.drive.data.DocumentTextSource
import app.tenshu.drive.data.FileIcon
import app.tenshu.drive.data.FileModel
import app.tenshu.drive.ui.common.search.PictureSearchPhase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import org.tenshu.inference.ContentSearchUnavailable
import org.tenshu.inference.InferenceCapability
import org.tenshu.viewmodel.test.vmTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Search inside documents in Drive on iOS (`drive-content-search.md` §22): the search bar asks the
 * installed source, the line under the results, and the Settings screen's state.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DriveDocumentSearchTest {

    private val dispatcher = StandardTestDispatcher()

    @BeforeTest fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest fun tearDown() {
        DriveReadSurface.installFakes()
        Dispatchers.resetMain()
    }

    private fun file(path: String) = FileModel.File(path, path.substringAfterLast('/'), "", FileIcon.Document)

    @Test
    fun theSearchBarAsksTheInstalledSource_andShowsThePassage() = vmTest(dispatcher) { vms ->
        val invoice = file("/Letters/2026.pdf")
        DriveReadSurface.installRepository(FakeFilesRepository(initialListing = listOf(invoice)))
        DriveReadSurface.installDocumentSearch(
            DocumentTextSource { _, _ -> DocumentTextResult.Found(listOf(DocumentTextHit(invoice, "the passage"))) },
            settings = null,
        )
        val vm = vms.own(DriveSearchSurface.search())

        vm.onQueryChanged("passage")
        advanceUntilIdle()

        val documents = vm.uiState.value.documentHits
        assertEquals(listOf("/Letters/2026.pdf"), documents.map { it.path })
        assertEquals("the passage", documents.single().subLine, "the row's second line is the passage")
    }

    /** ⚠⚠ Every other install puts back the source that asks nothing: the EPC client has no inference service. */
    @Test
    fun theFakesInstallAsksNothing() = vmTest(dispatcher) { vms ->
        var asked = 0
        DriveReadSurface.installDocumentSearch(DocumentTextSource { _, _ -> asked++; DocumentTextResult.Found(emptyList()) }, settings = null)
        DriveReadSurface.installFakes()
        val vm = vms.own(DriveSearchSurface.search())

        vm.onQueryChanged("anything")
        advanceUntilIdle()

        assertEquals(0, asked)
        assertEquals(PictureSearchPhase.NotBuiltHere, vm.uiState.value.documentSearch)
        assertEquals(false, DriveSettingsSurface.documentSearchOffered(), "no Settings row over the fakes")
    }

    /**
     * ⚠⚠ The bar lives as long as Files, and the shared store's host may rebuild Drive's graph in the
     * meantime: a source read once when the bar was built would keep asking the stopped graph.
     */
    @Test
    fun theSearchBarAsksTheSourceInstalledAtEachSearch_notTheOneItWasBuiltOver() = vmTest(dispatcher) { vms ->
        val invoice = file("/Letters/2026.pdf")
        DriveReadSurface.installRepository(FakeFilesRepository(initialListing = listOf(invoice)))
        val asked = mutableListOf<String>()
        fun source(name: String) = DocumentTextSource { _, _ ->
            asked += name
            DocumentTextResult.Found(listOf(DocumentTextHit(invoice, name)))
        }
        DriveReadSurface.installDocumentSearch(source("stopped graph"), settings = null)
        val vm = vms.own(DriveSearchSurface.search())

        DriveReadSurface.installDocumentSearch(source("rebuilt graph"), settings = null)
        vm.onQueryChanged("passage")
        advanceUntilIdle()

        assertEquals(listOf("rebuilt graph"), asked)
        assertEquals("rebuilt graph", vm.uiState.value.documentHits.single().subLine)
    }

    /** A binding over a repository that offers the one switch and holds no index. */
    private fun settingsBinding(): DriveDocumentSearchBinding {
        val consents = object : ModelsConsents {
            override fun consents(): Flow<List<CapabilityConsent>> = flowOf(emptyList())
            override suspend fun setRealmConsent(capability: InferenceCapability, allowed: Boolean) = true
            override suspend fun setDeviceConsent(capability: InferenceCapability, allowed: Boolean) = true
        }
        val noIndex = object : DocumentIndexSource {
            override val indexedHere = false
            override val progress: Flow<IndexPassPosition?> = flowOf(null)
            override val lastPass: Flow<LastDocumentPass?> = flowOf(null)
            override suspend fun standing(): DocumentIndexStanding? = null
        }
        val pause = object : IndexingPause {
            override fun paused(): Flow<Boolean> = flowOf(false)
            override suspend fun set(paused: Boolean) = Unit
        }
        val repository = DocumentSearchRepository(consents, noIndex, pause) { IndexStartOutcome.Started }
        return DriveDocumentSearchBinding(ModelsViewModel(repository, forTheModelsScreen = false))
    }

    /**
     * §23: on a phone whose pass reads scans, the screen offers their switch, reads its two answers,
     * and its presses write `TEXT_IN_IMAGES` alone, never the document switch under it.
     */
    @Test
    fun theScansSwitch_isOfferedWhereScansAreRead_andWritesItsOwnConsent() = vmTest(dispatcher) { vms ->
        val writes = mutableListOf<String>()
        val stored = kotlinx.coroutines.flow.MutableStateFlow(
            listOf(
                CapabilityConsent(InferenceCapability.TEXT_IN_DOCUMENTS, realm = true, device = true),
                CapabilityConsent(InferenceCapability.TEXT_IN_IMAGES),
            ),
        )
        val consents = object : ModelsConsents {
            override fun consents(): Flow<List<CapabilityConsent>> = stored
            override suspend fun setRealmConsent(capability: InferenceCapability, allowed: Boolean): Boolean {
                writes += "$capability realm=$allowed"
                stored.value = stored.value.map { if (it.capability == capability) it.copy(realm = allowed) else it }
                return true
            }
            override suspend fun setDeviceConsent(capability: InferenceCapability, allowed: Boolean): Boolean {
                writes += "$capability device=$allowed"
                stored.value = stored.value.map { if (it.capability == capability) it.copy(device = allowed) else it }
                return true
            }
        }
        val readsScans = object : DocumentIndexSource {
            override val indexedHere = true
            override val readsTextInImages = true
            override val progress: Flow<IndexPassPosition?> = flowOf(null)
            override val lastPass: Flow<LastDocumentPass?> = flowOf(null)
            override suspend fun standing(): DocumentIndexStanding? = DocumentIndexStanding(searchable = 1, passCompleted = true)
        }
        val pause = object : IndexingPause {
            override fun paused(): Flow<Boolean> = flowOf(false)
            override suspend fun set(paused: Boolean) = Unit
        }
        val vm = vms.own(ModelsViewModel(DocumentSearchRepository(consents, readsScans, pause) { IndexStartOutcome.Started }, forTheModelsScreen = false))
        val binding = DriveDocumentSearchBinding(vm)
        advanceUntilIdle()
        assertTrue(binding.current().imagesOffered)
        assertTrue(binding.current().imagesReadHere)
        assertFalse(binding.current().imagesOn || binding.current().imagesOnHere, "off until asked: absence is no")

        binding.setImagesOn(true)
        advanceUntilIdle()
        assertTrue(binding.current().imagesOn && binding.current().imagesOnHere, "${binding.current()}")
        binding.setImagesOnHere(false)
        advanceUntilIdle()
        assertTrue(binding.current().imagesOn && !binding.current().imagesOnHere)
        assertTrue(writes.isNotEmpty() && writes.all { it.startsWith("TEXT_IN_IMAGES") }, "$writes")
        assertTrue(binding.current().on && binding.current().onHere, "the document switch is untouched")
    }

    /**
     * ⚠⚠ §26.6: with *Search inside documents* on in the realm but off on this phone, the scans switch
     * is drawn, and an on alone would read nothing. The screen is told to ask, and either on writes
     * this phone's documents answer first.
     */
    @Test
    fun theScansSwitch_withDocumentsOffHere_turnsThemOnFirst() = vmTest(dispatcher) { vms ->
        for (pressHere in listOf(false, true)) {
            val writes = mutableListOf<String>()
            val stored = kotlinx.coroutines.flow.MutableStateFlow(
                listOf(
                    CapabilityConsent(InferenceCapability.TEXT_IN_DOCUMENTS, realm = true),
                    CapabilityConsent(InferenceCapability.TEXT_IN_IMAGES, realm = pressHere),
                ),
            )
            val consents = object : ModelsConsents {
                override fun consents(): Flow<List<CapabilityConsent>> = stored
                override suspend fun setRealmConsent(capability: InferenceCapability, allowed: Boolean): Boolean {
                    writes += "$capability realm=$allowed"
                    stored.value = stored.value.map { if (it.capability == capability) it.copy(realm = allowed) else it }
                    return true
                }
                override suspend fun setDeviceConsent(capability: InferenceCapability, allowed: Boolean): Boolean {
                    writes += "$capability device=$allowed"
                    stored.value = stored.value.map { if (it.capability == capability) it.copy(device = allowed) else it }
                    return true
                }
            }
            val readsScans = object : DocumentIndexSource {
                override val indexedHere = true
                override val readsTextInImages = true
                override val progress: Flow<IndexPassPosition?> = flowOf(null)
                override val lastPass: Flow<LastDocumentPass?> = flowOf(null)
                override suspend fun standing(): DocumentIndexStanding? = null
            }
            val pause = object : IndexingPause {
                override fun paused(): Flow<Boolean> = flowOf(false)
                override suspend fun set(paused: Boolean) = Unit
            }
            val vm = vms.own(ModelsViewModel(DocumentSearchRepository(consents, readsScans, pause) { IndexStartOutcome.Started }, forTheModelsScreen = false))
            val binding = DriveDocumentSearchBinding(vm)
            advanceUntilIdle()
            assertTrue(binding.current().imagesNeedDocumentsHere, "the screen asks first")

            if (pressHere) binding.setImagesOnHere(true) else binding.setImagesOn(true)
            advanceUntilIdle()
            assertEquals(
                listOf("TEXT_IN_DOCUMENTS realm=true", "TEXT_IN_DOCUMENTS device=true", "TEXT_IN_IMAGES realm=true", "TEXT_IN_IMAGES device=true"),
                writes,
                "pressHere=$pressHere",
            )
            assertTrue(binding.current().onHere && binding.current().imagesOnHere)
            assertFalse(binding.current().imagesNeedDocumentsHere)
        }
    }

    /** CS5-D22: a phone that reads no scans is offered the switch too, said as finding what others read. */
    @Test
    fun theScansSwitch_isOfferedWhereScansAreNotRead_inOtherWords() {
        fun index(reads: Boolean) = object : DocumentIndexSource {
            override val indexedHere = true
            override val readsTextInImages = reads
            override val progress: Flow<IndexPassPosition?> = flowOf(null)
            override val lastPass: Flow<LastDocumentPass?> = flowOf(null)
            override suspend fun standing(): DocumentIndexStanding? = null
        }
        val finds = screen(capabilities = documentSearchCapabilities(index(reads = false)))
        assertTrue(finds.imagesOffered)
        assertFalse(finds.imagesReadHere)
        assertTrue(screen(capabilities = documentSearchCapabilities(index(reads = true))).imagesReadHere)
        assertFalse(screen().imagesOffered, "the base capabilities hold the document switch alone")
    }

    /**
     * ⚠⚠ A *Search inside documents* screen open across a rebuild holds the stopped graph's view
     * model; it builds again only because its binding names an install the count has left.
     */
    @Test
    fun aSettingsBindingNamesItsInstall_andEveryInstallMovesTheCount() = vmTest(dispatcher) { vms ->
        DriveReadSurface.installDocumentSearch(DocumentTextSource.NotBuiltHere, settings = ::settingsBinding)
        val built = assertNotNull(DriveSettingsSurface.documentSearch()).also { vms.own(it.viewModel) }
        assertEquals(DriveSettingsSurface.documentSearchInstalls.value, built.install)

        DriveReadSurface.installDocumentSearch(DocumentTextSource.NotBuiltHere, settings = ::settingsBinding)
        assertNotEquals(built.install, DriveSettingsSurface.documentSearchInstalls.value, "a rebuild moves the count")
        val rebuilt = assertNotNull(DriveSettingsSurface.documentSearch()).also { vms.own(it.viewModel) }
        assertEquals(DriveSettingsSurface.documentSearchInstalls.value, rebuilt.install)

        val beforeTeardown = DriveSettingsSurface.documentSearchInstalls.value
        DriveReadSurface.installFakes()
        assertNotEquals(beforeTeardown, DriveSettingsSurface.documentSearchInstalls.value, "a teardown moves it too")
        assertNull(DriveSettingsSurface.documentSearch(), "and what the screen builds next is nothing")
    }

    /**
     * ⚠⚠ An install that lands while a binding is being built leaves it stamped with the EARLIER
     * count, so the screen builds once more. Stamped with the later one, it would sit over the graph
     * that was replaced and never build again.
     */
    @Test
    fun anInstallDuringABuild_leavesTheBindingBehindTheCount() = vmTest(dispatcher) { vms ->
        DriveReadSurface.installDocumentSearch(DocumentTextSource.NotBuiltHere, settings = {
            DriveReadSurface.installDocumentSearch(DocumentTextSource.NotBuiltHere, settings = ::settingsBinding)
            settingsBinding()
        })

        val raced = assertNotNull(DriveSettingsSurface.documentSearch()).also { vms.own(it.viewModel) }

        assertNotEquals(DriveSettingsSurface.documentSearchInstalls.value, raced.install, "the screen must see it is behind")
    }

    @Test
    fun theLineUnderTheResults_isTheSharedBarsRule() {
        fun refused(reason: String) = DriveSearchSurface.documentLine(PictureSearchPhase.Unavailable(reason))

        assertEquals(DocumentSearchLine.OFF, refused(ContentSearchUnavailable.Reasons.NO_CONSENT))
        assertEquals(DocumentSearchLine.NOT_INDEXED, refused(ContentSearchUnavailable.Reasons.NOT_INDEXED))
        assertEquals(DocumentSearchLine.UNAVAILABLE, refused("aReasonNobodyNamed"), "an unknown reason is never silence")
        assertNull(refused(ContentSearchUnavailable.Reasons.NO_INDEX))
        assertNull(refused(ContentSearchUnavailable.Reasons.QUERY_TOO_SHORT))
        assertEquals(DocumentSearchLine.FAILED, DriveSearchSurface.documentLine(PictureSearchPhase.Failed))
        assertNull(DriveSearchSurface.documentLine(PictureSearchPhase.Found))
        assertNull(DriveSearchSurface.documentLine(PictureSearchPhase.Searching))
        assertNull(DriveSearchSurface.documentLine(PictureSearchPhase.NotBuiltHere))
    }

    private fun screen(
        capabilities: ModelsCapabilities = DocumentSearchCapabilities,
        realm: Boolean = true,
        device: Boolean = true,
        documents: DocumentIndexingState? = DocumentIndexingState(searchable = 3, passCompleted = true),
        paused: Boolean = false,
        message: ModelsMessage? = null,
    ) = documentSearchSettings(
        ModelsUiState(
            capabilities = capabilities,
            consents = listOf(CapabilityConsent(InferenceCapability.TEXT_IN_DOCUMENTS, realm = realm, device = device)),
            consentsRead = true,
            documentIndexing = documents,
            indexingPaused = paused,
            message = message,
        ),
    )

    @Test
    fun theStatusLine_followsTheModelsScreensOrder() {
        assertEquals(DocumentIndexLine.SEARCHABLE, screen().line)
        assertEquals(3, screen().searchable)
        assertEquals(DocumentIndexLine.PAUSED, screen(paused = true).line)
        assertEquals(DocumentIndexLine.LOOKING, screen(documents = DocumentIndexingState(indexing = true)).line)
        assertEquals(DocumentIndexLine.PROGRESS, screen(documents = DocumentIndexingState(indexing = true, done = 1, total = 4)).line)
        assertEquals(DocumentIndexLine.UNREADABLE, screen(documents = DocumentIndexingState(searchable = null)).line)
        assertEquals(DocumentIndexLine.NOT_INDEXED, screen(documents = DocumentIndexingState(searchable = 0, passCompleted = false)).line)
        assertNull(screen(documents = null).line, "no index here, no status and no Index now")
        val last = screen(documents = DocumentIndexingState(searchable = 3, passCompleted = true, lastPass = LastDocumentPass(2, 1)))
        assertEquals(2 to 1, last.notOnDevice to last.unreadable)
    }

    /** ⚠⚠ No count under a switch that is off: the withdrawal is deleting the index it would describe. */
    @Test
    fun noStatusWhileOff_unlessAPassStillRuns() {
        assertNull(screen(realm = false, device = false).line)
        assertNull(screen(device = false).line)
        assertEquals(
            DocumentIndexLine.PROGRESS,
            screen(device = false, documents = DocumentIndexingState(indexing = true, done = 1, total = 2)).line,
        )
    }

    @Test
    fun aPressesAnswer_isSaidOnce() {
        assertEquals(DocumentSearchNote.STARTED, screen(message = ModelsMessage.DocumentIndexingStarted).note)
        assertEquals(DocumentSearchNote.NO_CONSENT, screen(message = ModelsMessage.DocumentIndexNoConsent).note)
        assertEquals(DocumentSearchNote.PAUSED, screen(message = ModelsMessage.IndexPaused).note)
        assertEquals(DocumentSearchNote.NOT_READY, screen(message = ModelsMessage.DocumentIndexNotReady).note)
        assertEquals(DocumentSearchNote.FAILED, screen(message = ModelsMessage.DocumentIndexFailed).note)
        assertEquals(DocumentSearchNote.NOT_SAVED, screen(message = ModelsMessage.ConsentNotSaved).note)
        assertNull(screen(message = ModelsMessage.IndexingStarted).note, "the photo pass's words are not this screen's")
    }
}
