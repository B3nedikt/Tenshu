package app.tenshu.photos

import app.tenshu.photos.ui.setup.SetUpOutcome
import app.tenshu.photos.ui.setup.SetupProgress
import app.tenshu.photos.ui.setup.SetupSheet
import app.tenshu.photos.ui.setup.SetupSheet.Feature
import app.tenshu.photos.ui.setup.SetupSheet.Status
import app.tenshu.photos.ui.setup.SetupSheetSource
import app.tenshu.photos.ui.setup.SetupSheetState
import app.tenshu.photos.ui.setup.realmAnswers
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.tenshu.inference.FeatureSetupState.Phases
import org.tenshu.inference.InferenceCapability
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** `photos-feature-onboarding.md` §4 and OB-D9: the sheet's rules. */
class SetupSheetTest {

    private val search = SetupSheet.CatalogEntry("siglip", listOf(InferenceCapability.SEMANTIC_IMAGE_SEARCH.id), 380_000_000)
    private val ocr = SetupSheet.CatalogEntry("ppocr", listOf(InferenceCapability.TEXT_IN_IMAGES.id), 14_000_000)
    private val detector = SetupSheet.CatalogEntry(
        "detector",
        listOf(InferenceCapability.FACE_CLUSTERING.id, InferenceCapability.PET_RECOGNITION.id),
        20_000_000,
    )
    private val faces = SetupSheet.CatalogEntry("arcface", listOf(InferenceCapability.FACE_CLUSTERING.id), 80_000_000)

    private val off = SetupSheet.Consent(realm = false, device = false)

    private fun inputs(
        answered: Boolean? = false,
        catalog: List<SetupSheet.CatalogEntry>? = listOf(search, ocr, detector, faces),
        installed: Set<String>? = emptySet(),
        consents: Map<InferenceCapability, SetupSheet.Consent>? = emptyMap(),
        backup: SetupSheet.Backup? = null,
        places: SetupSheet.Places? = null,
    ) = SetupSheet.Inputs(answered, catalog, installed, consents, backup, places = places)

    private val bavaria = SetupSheet.MapRegion("de-by", "Bavaria", 340_000_000)
    private val portugal = SetupSheet.MapRegion("pt", "Portugal", 860_000_000)
    private fun places(
        toDownload: List<SetupSheet.MapRegion> = listOf(bavaria, portugal),
        ready: Boolean = false,
        online: Boolean? = false,
        search: Boolean? = false,
    ) = SetupSheet.Places(toDownload, ready, online, search)

    /** Every row of page 1 already on here, so only a Places page could still ask anything. */
    private fun allOnHere() = inputs(
        installed = setOf("siglip", "ppocr", "detector", "arcface"),
        consents = InferenceCapability.entries.associateWith { SetupSheet.Consent(realm = true, device = true) },
    )

    private fun SetupSheet.Sheet.row(feature: Feature) = rows.single { it.feature == feature }

    @Test
    fun aFreshDeviceIsOfferedEveryOfferableFeatureOffWithItsSize() {
        val sheet = assertNotNull(SetupSheet.sheet(inputs()))

        assertEquals(listOf(Feature.SEARCH, Feature.WORDS, Feature.PEOPLE, Feature.PETS), sheet.rows.map { it.feature })
        assertTrue(sheet.rows.all { it.status == Status.OFF })
        assertEquals(380_000_000L, sheet.row(Feature.SEARCH).bytes)
        assertEquals(14_000_000L, sheet.row(Feature.WORDS).bytes)
        assertEquals(100_000_000L, sheet.row(Feature.PEOPLE).bytes)
    }

    /** ⚠⚠ Unknown is no: any read that did not answer shows nothing. */
    @Test
    fun anythingUnknownShowsNoSheet() {
        assertNull(SetupSheet.sheet(inputs(answered = null)))
        assertNull(SetupSheet.sheet(inputs(catalog = null)))
        assertNull(SetupSheet.sheet(inputs(installed = null)))
        assertNull(SetupSheet.sheet(inputs(consents = null)))
        assertNull(SetupSheet.sheet(inputs(answered = true)))
    }

    /** OB-D9: no row offers a download that already happened. */
    @Test
    fun theSheetStartsFromWhatTheDeviceAlreadyHas() {
        val sheet = assertNotNull(
            SetupSheet.sheet(
                inputs(
                    installed = setOf("siglip", "detector"),
                    consents = mapOf(
                        InferenceCapability.SEMANTIC_IMAGE_SEARCH to SetupSheet.Consent(realm = true, device = true),
                        InferenceCapability.FACE_CLUSTERING to SetupSheet.Consent(realm = true, device = false),
                    ),
                ),
            ),
        )

        assertEquals(Status.READY, sheet.row(Feature.SEARCH).status)
        assertEquals(0L, sheet.row(Feature.SEARCH).bytes)
        assertEquals(Status.ON_ELSEWHERE, sheet.row(Feature.PEOPLE).status)
        assertEquals(80_000_000L, sheet.row(Feature.PEOPLE).bytes, "the shared detector is here already")
    }

    @Test
    fun aModelAnotherAppDownloadedIsSaidToBeHere() {
        val sheet = assertNotNull(SetupSheet.sheet(inputs(installed = setOf("siglip"))))
        assertEquals(Status.ALREADY_DOWNLOADED, sheet.row(Feature.SEARCH).status)
        assertEquals(0L, sheet.row(Feature.SEARCH).bytes)
    }

    /** OB-D9: if every row is on already, and backup where it exists, there is nothing to ask. */
    @Test
    fun everythingOnAlreadyShowsNoSheet() {
        val on = SetupSheet.Consent(realm = true, device = true)
        val all = inputs(
            installed = setOf("siglip", "ppocr", "detector", "arcface"),
            consents = InferenceCapability.entries.associateWith { on },
        )
        assertNull(SetupSheet.sheet(all))
        assertNull(SetupSheet.sheet(all.copy(backup = SetupSheet.Backup(enabled = true, videos = false))))
        assertNotNull(SetupSheet.sheet(all.copy(backup = SetupSheet.Backup(enabled = false, videos = false))), "backup is still off")
    }

    /** *By the words* is two features: documents on and photo text off is not *Ready*, and both are asked. */
    @Test
    fun theWordsRowIsReadyOnlyWhenBothOfItsFeaturesAreOn() {
        val on = SetupSheet.Consent(realm = true, device = true)
        val sheet = assertNotNull(
            SetupSheet.sheet(inputs(installed = setOf("ppocr"), consents = mapOf(InferenceCapability.TEXT_IN_DOCUMENTS to on))),
        )
        val words = sheet.row(Feature.WORDS)
        assertEquals(Status.ALREADY_DOWNLOADED, words.status)
        assertEquals(false, words.onHere)
        assertEquals(
            listOf(InferenceCapability.TEXT_IN_DOCUMENTS, InferenceCapability.TEXT_IN_IMAGES),
            SetupSheet.capabilitiesFor(sheet.rows, setOf(Feature.WORDS)),
        )
    }

    /** On for the realm but not here says so even when the model is already on this device. */
    @Test
    fun onElsewhereWinsOverAlreadyDownloaded() {
        val sheet = assertNotNull(
            SetupSheet.sheet(
                inputs(
                    installed = setOf("siglip"),
                    consents = mapOf(InferenceCapability.SEMANTIC_IMAGE_SEARCH to SetupSheet.Consent(realm = true, device = false)),
                ),
            ),
        )
        assertEquals(Status.ON_ELSEWHERE, sheet.row(Feature.SEARCH).status)
        assertEquals(true, sheet.row(Feature.SEARCH).downloaded, "and it still says the model is here")
    }

    /** A row no model serves has nothing downloaded: *No download*, not *Already downloaded*. */
    @Test
    fun aRowWithoutAModelIsNotSaidToBeDownloaded() {
        val inputs = inputs()
        val sheet = assertNotNull(
            SetupSheet.sheet(
                inputs.copy(catalog = inputs.catalog?.filterNot { InferenceCapability.TEXT_IN_IMAGES.id in it.capabilityIds || InferenceCapability.TEXT_IN_DOCUMENTS.id in it.capabilityIds }),
            ),
        )
        assertEquals(0L, sheet.row(Feature.WORDS).bytes)
        assertEquals(false, sheet.row(Feature.WORDS).downloaded)
    }

    /** ⚠ A backup that exists here but could not be read is unknown, so there is no sheet. */
    @Test
    fun anUnreadableBackupShowsNoSheet() {
        assertNull(SetupSheet.sheet(inputs().copy(backupUnknown = true)))
    }

    /** A row that cannot state its size gets no row (§4). */
    @Test
    fun aFeatureWithNoModelOrNoSizeHasNoRowButDocumentsNeedOnlyTheIndex() {
        val sheet = assertNotNull(SetupSheet.sheet(inputs(catalog = listOf(search.copy(byteSize = 0)))))
        assertEquals(listOf(Feature.WORDS), sheet.rows.map { it.feature })
        assertEquals(0L, sheet.row(Feature.WORDS).bytes)
    }

    /** The total counts a model two rows share once. */
    @Test
    fun theTotalCountsASharedModelOnce() {
        val rows = assertNotNull(SetupSheet.rows(inputs()))
        val people = SetupSheet.downloadBytes(rows, setOf(Feature.PEOPLE))
        val both = SetupSheet.downloadBytes(rows, setOf(Feature.PEOPLE, Feature.PETS))
        assertEquals(people, both, "pets need only the detector people already fetch")
        assertEquals(394_000_000L, SetupSheet.downloadBytes(rows, setOf(Feature.SEARCH, Feature.WORDS)))
    }

    /** *By the words in them* is the documents switch: both text features are asked for, documents first. */
    @Test
    fun theWordsRowAsksForTheDocumentsSwitchFirst() {
        val rows = assertNotNull(SetupSheet.rows(inputs()))
        assertEquals(
            listOf(InferenceCapability.TEXT_IN_DOCUMENTS, InferenceCapability.TEXT_IN_IMAGES),
            SetupSheet.capabilitiesFor(rows, setOf(Feature.WORDS)),
        )
    }

    @Test
    fun videosTurnBackupOnAndBackupOffTurnsVideosOff() {
        val withVideos = SetupSheet.withVideos(SetupSheet.Choice(), on = true)
        assertTrue(withVideos.backUp && withVideos.videos)
        val off = SetupSheet.withBackUp(withVideos, on = false)
        assertTrue(!off.backUp && !off.videos)
    }

    // ---- the holder ----

    private class FakeSource(var inputs: SetupSheet.Inputs) : SetupSheetSource {
        var answered = 0
        val asked = mutableListOf<Pair<List<InferenceCapability>, Boolean>>()
        var outcome: SetUpOutcome = SetUpOutcome.Started(emptyList())
        var lines: List<SetupProgress>? = emptyList()
        var backedUp: Boolean? = null
        var paused: Boolean? = null
        var answerLands = true
        /** Holds [setUp] until completed: a proxy that has not taken the features yet. */
        var setUpGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

        var device: String? = "device-1"
        var forgotten = 0
        val opened = kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        override fun realmOpened() = opened
        override suspend fun device() = device
        override fun forget() { forgotten++ }
        override suspend fun inputs() = inputs
        override suspend fun markAnswered(): Boolean { answered++; return answerLands }
        override suspend fun setUp(capabilities: List<InferenceCapability>, allowsCellular: Boolean): SetUpOutcome {
            asked += capabilities to allowsCellular
            setUpGate?.await()
            return outcome
        }
        var backUpLands = true
        override suspend fun backUp(videos: Boolean): Boolean { backedUp = videos; return backUpLands }
        override suspend fun progress() = lines
        override suspend fun setIndexingPaused(paused: Boolean) { this.paused = paused }

        var mapOnline: Boolean? = null
        val downloads = mutableListOf<Pair<List<String>, Boolean>>()
        var mapsLand = true
        var mapsGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        override suspend fun setMapOnline(on: Boolean): Boolean { mapOnline = on; return true }

        var searchOnline: Boolean? = null
        var searchWrites = 0
        var searchLands = true
        override suspend fun setSearchOnline(on: Boolean): Boolean {
            searchWrites++
            if (searchLands) searchOnline = on
            return searchLands
        }
        var appleMaps: Boolean? = null
        var appleWrites = 0
        var appleLands = true
        override suspend fun setAppleMaps(on: Boolean): Boolean {
            appleWrites++
            if (appleLands) appleMaps = on
            return appleLands
        }
        override suspend fun downloadMaps(regions: List<SetupSheet.MapRegion>, allowsCellular: Boolean, onBytes: (Long) -> Unit): Boolean {
            downloads += regions.map { it.regionId } to allowsCellular
            mapsGate?.await()
            onBytes(regions.first().byteSize)
            return mapsLand
        }
    }

    private fun line(phase: String, capability: InferenceCapability = InferenceCapability.SEMANTIC_IMAGE_SEARCH) =
        SetupProgress(capability, phase, "", 0, 0, 0, 0)

    private fun TestScope.state(source: FakeSource) = SetupSheetState(source, backgroundScope, pollEvery = 2.seconds)

    @Test
    fun continueAsksTheProxyForTheTickedRowsWithTheMobileDataChoice() = runTest {
        val source = FakeSource(inputs())
        val state = state(source)
        state.refresh()
        runCurrent()
        assertNotNull(state.sheet.value)

        state.accept(SetupSheet.Choice(features = setOf(Feature.SEARCH), allowsCellular = true))
        runCurrent()

        assertNull(state.sheet.value)
        assertEquals(1, source.answered)
        assertEquals(listOf(listOf(InferenceCapability.SEMANTIC_IMAGE_SEARCH) to true), source.asked)
    }

    /** Continue with nothing on is Skip: answered, nothing asked. */
    @Test
    fun continueWithNothingOnIsSkip() = runTest {
        val source = FakeSource(inputs())
        val state = state(source)
        state.refresh()
        runCurrent()

        state.accept(SetupSheet.Choice())
        runCurrent()

        assertEquals(1, source.answered)
        assertEquals(emptyList(), source.asked)
        assertNull(source.backedUp)
    }

    /** ⚠ An answered sheet never comes back in this run, whatever a later read says. */
    @Test
    fun anAnsweredSheetDoesNotComeBack() = runTest {
        val source = FakeSource(inputs())
        val state = state(source)
        state.refresh()
        runCurrent()
        state.skip()
        runCurrent()

        state.refresh()
        runCurrent()

        assertNull(state.sheet.value)
    }

    /**
     * ⚠⚠ Control can be forgotten and paired anew while Photos keeps running: that device answered
     * nothing, so the sheet comes back without a restart (§24).
     */
    @Test
    fun aNewPairingBringsTheSheetBack() = runTest {
        val source = FakeSource(inputs())
        val state = state(source)
        state.refresh()
        runCurrent()
        state.skip()
        runCurrent()

        source.device = null
        state.refresh()
        runCurrent()
        assertNull(state.sheet.value, "an unknown device is not a new one")

        source.device = "device-2"
        state.refresh()
        runCurrent()

        assertEquals(1, source.forgotten)
        assertNotNull(state.sheet.value)
    }

    /** ⚠⚠ A yes the old pairing could not store is not written for the new one, nor counted as its answer. */
    @Test
    fun aNewPairingInheritsNothingUnstored() = runTest {
        val source = FakeSource(inputs(places = places())).apply { searchLands = false; answerLands = false; mapsLand = false }
        val state = state(source)
        state.refresh()
        runCurrent()
        state.accept(SetupSheet.Choice(searchOnline = true, downloadMaps = true))
        runCurrent()
        val writes = source.searchWrites
        val downloads = source.downloads.size
        val answers = source.answered

        source.searchLands = true
        source.answerLands = true
        source.device = "device-2"
        state.refresh()
        runCurrent()

        assertEquals(writes, source.searchWrites)
        assertEquals(downloads, source.downloads.size)
        assertEquals(answers, source.answered)
        assertNull(state.maps.value)
        assertNotNull(state.sheet.value)
    }

    /** ⚠ A download still running for the old pairing must not swallow the new one's *Download maps*. */
    @Test
    fun aNewPairingsDownloadMapsIsNotLostToTheOldOnes() = runTest {
        val source = FakeSource(inputs(places = places())).apply { mapsGate = kotlinx.coroutines.CompletableDeferred() }
        val state = state(source)
        state.refresh()
        runCurrent()
        state.accept(SetupSheet.Choice(downloadMaps = true))
        runCurrent()
        assertEquals(1, source.downloads.size)

        source.device = "device-2"
        state.refresh()
        runCurrent()
        source.mapsGate = null
        state.accept(SetupSheet.Choice(downloadMaps = true))
        runCurrent()

        assertEquals(2, source.downloads.size)
        assertNull(state.maps.value)
    }

    /** Unlocked in Control after Photos was back in front: no resume or focus is left to read again. */
    @Test
    fun aRealmThatOpensIsReadAgain() = runTest {
        val source = FakeSource(inputs().copy(answered = null))
        val state = state(source)
        state.refresh()
        runCurrent()
        assertNull(state.sheet.value)

        source.inputs = inputs()
        source.opened.emit(Unit)
        runCurrent()

        assertNotNull(state.sheet.value)
    }

    /** ⚠⚠ No realm and a locked one look like an empty library: neither may ask (§24). */
    @Test
    fun onlyAnOpenRealmCanSayTheSheetWasNotAnswered() {
        assertTrue(realmAnswers("owner", "online"))
        assertTrue(realmAnswers("owner", null))
        assertFalse(realmAnswers(null, "online"))
        assertFalse(realmAnswers("owner", "locked"))
    }

    /** An older Control that cannot set up: the ticked rows fall back to their pages (§5). */
    @Test
    fun anOlderControlFallsBackToTheTopicRoute() = runTest {
        val source = FakeSource(inputs()).apply { outcome = SetUpOutcome.NotServed }
        val state = state(source)
        state.refresh()
        runCurrent()

        state.accept(SetupSheet.Choice(features = setOf(Feature.SEARCH, Feature.PEOPLE)))
        runCurrent()

        assertEquals(listOf(Feature.SEARCH, Feature.PEOPLE), state.fallback.value)
    }

    /** ⚠⚠ Control restarting under a running setup: the line must not stand on its last numbers for good. */
    @Test
    fun aReadThatFailsMidSetupIsTriedAgain() = runTest {
        val source = FakeSource(inputs()).apply {
            outcome = SetUpOutcome.Started(listOf(line(Phases.QUEUED)))
            lines = listOf(line(Phases.DOWNLOADING))
        }
        val state = state(source)
        state.refresh()
        runCurrent()
        state.accept(SetupSheet.Choice(features = setOf(Feature.SEARCH)))
        runCurrent()
        assertEquals(listOf(Phases.DOWNLOADING), state.strip.value.map { it.phase })

        source.lines = null
        advanceTimeBy(10.seconds)
        source.lines = emptyList()
        advanceTimeBy(2.seconds)
        runCurrent()

        assertEquals(emptyList(), state.strip.value, "the setup is gone, and so is its line")
    }

    /** The strip follows the proxy while a setup is under way, and a finished line leaves it. */
    @Test
    fun theStripFollowsASetupUntilItIsDone() = runTest {
        val source = FakeSource(inputs()).apply {
            outcome = SetUpOutcome.Started(listOf(line(Phases.QUEUED)))
            lines = listOf(line(Phases.DOWNLOADING))
        }
        val state = state(source)
        state.refresh()
        runCurrent()
        state.accept(SetupSheet.Choice(features = setOf(Feature.SEARCH), backUp = true, videos = true))
        runCurrent()
        assertEquals(listOf(Phases.DOWNLOADING), state.strip.value.map { it.phase })
        assertEquals(true, source.backedUp)

        source.lines = listOf(line(Phases.DONE))
        advanceTimeBy(2.seconds)
        runCurrent()

        assertEquals(emptyList(), state.strip.value)
    }

    @Test
    fun pauseWritesTheSwitch() = runTest {
        val source = FakeSource(inputs())
        val state = state(source)
        state.setPaused(true)
        runCurrent()
        assertEquals(true, source.paused)
        assertTrue(state.paused.value)
    }

    /** A line the user dismissed stays gone while the proxy still reports it. */
    @Test
    fun aDismissedLineStaysGone() = runTest {
        val source = FakeSource(inputs()).apply {
            outcome = SetUpOutcome.Started(listOf(line(Phases.QUEUED), line(Phases.QUEUED, InferenceCapability.FACE_CLUSTERING)))
            lines = listOf(line(Phases.FAILED), line(Phases.DOWNLOADING, InferenceCapability.FACE_CLUSTERING))
        }
        val state = state(source)
        state.refresh()
        runCurrent()
        state.accept(SetupSheet.Choice(features = setOf(Feature.SEARCH, Feature.PEOPLE)))
        runCurrent()
        assertEquals(2, state.strip.value.size)

        state.dismiss(InferenceCapability.SEMANTIC_IMAGE_SEARCH)
        advanceTimeBy(2.seconds)
        runCurrent()
        state.refresh()
        runCurrent()

        assertEquals(listOf(InferenceCapability.FACE_CLUSTERING), state.strip.value.map { it.capability })
    }

    /** ⚠ The user pressed Continue: a refused feature is offered its page, not dropped in silence. */
    @Test
    fun aRefusedFeatureFallsBackToItsPage() = runTest {
        val source = FakeSource(inputs()).apply {
            outcome = SetUpOutcome.Started(listOf(line(Phases.REFUSED, InferenceCapability.FACE_CLUSTERING), line(Phases.QUEUED)))
            lines = listOf(line(Phases.DOWNLOADING))
        }
        val state = state(source)
        state.refresh()
        runCurrent()
        state.accept(SetupSheet.Choice(features = setOf(Feature.SEARCH, Feature.PEOPLE)))
        runCurrent()

        assertEquals(listOf(Feature.PEOPLE), state.fallback.value)
        assertEquals(listOf(InferenceCapability.SEMANTIC_IMAGE_SEARCH), state.strip.value.map { it.capability })
    }

    /** A first pass that ended PAUSED is not restarted by the proxy: Resume asks for it again. */
    @Test
    fun resumeAsksAgainForAPausedSetup() = runTest {
        val source = FakeSource(inputs()).apply {
            outcome = SetUpOutcome.Started(listOf(line(Phases.PAUSED)))
            lines = listOf(line(Phases.PAUSED))
        }
        val state = state(source)
        state.refresh()
        runCurrent()
        state.accept(SetupSheet.Choice(features = setOf(Feature.SEARCH), allowsCellular = true))
        runCurrent()
        assertEquals(1, source.asked.size)

        state.setPaused(false)
        runCurrent()

        assertEquals(false, source.paused)
        assertEquals(listOf(InferenceCapability.SEMANTIC_IMAGE_SEARCH) to true, source.asked.last())
    }

    /** An answer that did not store is written again at the next read, and the sheet stays away. */
    @Test
    fun anAnswerThatDidNotStoreIsTriedAgain() = runTest {
        val source = FakeSource(inputs()).apply { answerLands = false }
        val state = state(source)
        state.refresh()
        runCurrent()
        state.skip()
        runCurrent()
        source.answerLands = true

        state.refresh()
        runCurrent()

        assertEquals(2, source.answered)
        assertNull(state.sheet.value)
    }

    /** iOS has no document index: *By the words* is judged and asked for over photo text alone. */
    @Test
    fun aFeatureThisDeviceCannotRunIsLeftOutOfItsRow() {
        val on = SetupSheet.Consent(realm = true, device = true)
        val inputs = inputs(
            catalog = listOf(search),
            consents = mapOf(InferenceCapability.TEXT_IN_IMAGES to on),
        ).copy(notHere = setOf(InferenceCapability.TEXT_IN_DOCUMENTS))
        val rows = assertNotNull(SetupSheet.rows(inputs))
        val words = rows.single { it.feature == Feature.WORDS }
        assertEquals(Status.READY, words.status)
        assertEquals(listOf(InferenceCapability.TEXT_IN_IMAGES), words.capabilities)

        val fresh = assertNotNull(SetupSheet.rows(inputs.copy(consents = emptyMap())))
        assertEquals(
            listOf(InferenceCapability.TEXT_IN_IMAGES),
            SetupSheet.capabilitiesFor(fresh, setOf(Feature.WORDS)),
        )
    }

    /** A feature with half its request taken is under way, not a failure to fall back on. */
    @Test
    fun aHalfRefusedFeatureDoesNotFallBack() = runTest {
        val source = FakeSource(inputs()).apply {
            outcome = SetUpOutcome.Started(
                listOf(
                    line(Phases.REFUSED, InferenceCapability.TEXT_IN_DOCUMENTS),
                    line(Phases.QUEUED, InferenceCapability.TEXT_IN_IMAGES),
                ),
            )
            lines = listOf(line(Phases.DOWNLOADING, InferenceCapability.TEXT_IN_IMAGES))
        }
        val state = state(source)
        state.refresh()
        runCurrent()
        state.accept(SetupSheet.Choice(features = setOf(Feature.WORDS)))
        runCurrent()

        assertEquals(emptyList(), state.fallback.value)
        assertEquals(listOf(InferenceCapability.TEXT_IN_IMAGES), state.strip.value.map { it.capability })
    }

    // ---- OB-D8, the *Places* page ----

    @Test
    fun thePlacesPageComesOnlyWhenItsSwitchCouldBeRead() {
        assertEquals(places(), SetupSheet.sheet(inputs(places = places()))?.places)
        // ⚠ Unknown is no: an unread switch would be offered off over a yes the user already gave.
        assertNull(SetupSheet.sheet(inputs(places = places(online = null)))?.places)
        assertNull(SetupSheet.sheet(inputs())?.places, "no places map: no page")
    }

    @Test
    fun noCatalogRegionCoversTheLibrarySoNoMapsRow() {
        val page = places(toDownload = emptyList())
        assertFalse(page.offersMaps)
        assertTrue(places(toDownload = emptyList(), ready = true).offersMaps, "covered already: drawn on, Ready")
    }

    /** OB-D9 across both pages: a device with everything on, page 2 included, is not asked again. */
    @Test
    fun everyRowOnBothPagesAlreadyOnShowsNoSheet() {
        assertNull(SetupSheet.sheet(allOnHere()))
        assertNull(SetupSheet.sheet(allOnHere().copy(places = places(toDownload = emptyList(), ready = true, online = true, search = true))))
        val placesLeft = assertNotNull(SetupSheet.sheet(allOnHere().copy(places = places(online = false))))
        assertTrue(placesLeft.rows.all { it.status == Status.READY })
        assertNotNull(placesLeft.places)
    }

    @Test
    fun theTotalCountsTheMapsOnlyWhenTicked() {
        val sheet = assertNotNull(SetupSheet.sheet(inputs(places = places())))
        val search = SetupSheet.Choice(features = setOf(Feature.SEARCH))
        assertEquals(380_000_000L, SetupSheet.totalBytes(sheet, sheet.rows, search))
        assertEquals(380_000_000L + 1_200_000_000L, SetupSheet.totalBytes(sheet, sheet.rows, search.copy(downloadMaps = true)))
    }

    @Test
    fun aPlacesChoiceAloneIsNotSkip() {
        assertFalse(SetupSheet.Choice(mapOnline = true).isEmpty)
        assertFalse(SetupSheet.Choice(downloadMaps = true).isEmpty)
    }

    @Test
    fun doneWritesTheMapSwitchAndDownloadsTheMissingRegionsWithTheMobileDataChoice() = runTest {
        val source = FakeSource(inputs(places = places()))
        val state = state(source)
        state.refresh()
        runCurrent()
        assertNotNull(state.sheet.value?.places)

        state.accept(SetupSheet.Choice(downloadMaps = true, mapOnline = true, allowsCellular = true))
        runCurrent()

        assertEquals(true, source.mapOnline)
        assertEquals(listOf(listOf("de-by", "pt") to true), source.downloads)
        assertEquals(emptyList(), source.asked, "no feature ticked: setUpFeatures is not asked")
        assertNull(state.maps.value, "landed: the map line goes")
    }

    @Test
    fun doneWithPage2OffAppliesPage1Alone() = runTest {
        val source = FakeSource(inputs(places = places()))
        val state = state(source)
        state.refresh()
        runCurrent()

        state.accept(SetupSheet.Choice(features = setOf(Feature.SEARCH)))
        runCurrent()

        assertNull(source.mapOnline)
        assertEquals(emptyList(), source.downloads)
        assertEquals(listOf(listOf(InferenceCapability.SEMANTIC_IMAGE_SEARCH) to false), source.asked)
    }

    @Test
    fun aFailedMapDownloadStaysOnTheStripUntilDismissed() = runTest {
        val source = FakeSource(inputs(places = places())).apply { mapsLand = false }
        val state = state(source)
        state.refresh()
        runCurrent()

        state.accept(SetupSheet.Choice(downloadMaps = true))
        runCurrent()

        assertEquals(true, state.maps.value?.failed)
        state.dismissMaps()
        assertNull(state.maps.value)
    }

    @Test
    fun aPlacesPageWithEveryRowOnIsNotDrawn() {
        val sheet = assertNotNull(SetupSheet.sheet(inputs(places = places(toDownload = emptyList(), ready = true, online = true, search = true))))
        assertNull(sheet.places)
    }

    /** Maps refused on mobile data wait for Wi-Fi: tried again at the next read, until dismissed. */
    @Test
    fun aRefusedMapDownloadIsTriedAgainAtTheNextReadUntilDismissed() = runTest {
        val source = FakeSource(inputs(places = places())).apply { mapsLand = false }
        val state = state(source)
        state.refresh()
        runCurrent()
        state.accept(SetupSheet.Choice(downloadMaps = true))
        runCurrent()
        assertEquals(1, source.downloads.size)

        source.mapsLand = true
        state.refresh()
        runCurrent()
        assertEquals(2, source.downloads.size)
        assertNull(state.maps.value)

        state.refresh()
        runCurrent()
        assertEquals(2, source.downloads.size, "landed: nothing left to try")
    }

    @Test
    fun aDismissedMapLineStopsTheRetries() = runTest {
        val source = FakeSource(inputs(places = places())).apply { mapsLand = false }
        val state = state(source)
        state.refresh()
        runCurrent()
        state.accept(SetupSheet.Choice(downloadMaps = true))
        runCurrent()
        state.dismissMaps()
        state.refresh()
        runCurrent()
        assertEquals(1, source.downloads.size)
    }

    /** ⚠ A re-read whose Places part failed keeps the page that is up: the user may be on it. */
    @Test
    fun aFailedPlacesReReadKeepsThePageThatIsUp() = runTest {
        val source = FakeSource(inputs(places = places()))
        val state = state(source)
        state.refresh()
        runCurrent()
        val up = assertNotNull(state.sheet.value?.places)

        source.inputs = inputs(places = null)
        state.refresh()
        runCurrent()
        assertEquals(up, state.sheet.value?.places)
    }

    // ---- §19, *Find places by name online*: the Places page's third row ----

    /** ⚠ Unknown is no, as for the map switch: an unread search switch is no page. */
    @Test
    fun thePlacesPageNeedsTheSearchSwitchReadToo() {
        assertNull(SetupSheet.sheet(inputs(places = places(search = null)))?.places)
        assertNotNull(SetupSheet.sheet(inputs(places = places(search = false)))?.places)
    }

    /** OB-D9: the maps and the map switch on, the search switch off, and the page still asks. */
    @Test
    fun theSearchSwitchAloneOffStillAsks() {
        val page = places(toDownload = emptyList(), ready = true, online = true, search = false)
        assertFalse(page.allOn)
        assertEquals(page, assertNotNull(SetupSheet.sheet(allOnHere().copy(places = page))).places)
        assertTrue(page.copy(searchOnline = true).allOn)
    }

    @Test
    fun aSearchOnlineChoiceAloneIsNotSkip() {
        assertFalse(SetupSheet.Choice(searchOnline = true).isEmpty)
        assertTrue(SetupSheet.Choice().isEmpty)
    }

    @Test
    fun doneWritesTheSearchSwitch_andOnlyIt() = runTest {
        val source = FakeSource(inputs(places = places()))
        val state = state(source)
        state.refresh()
        runCurrent()

        state.accept(SetupSheet.Choice(searchOnline = true))
        runCurrent()

        assertEquals(true, source.searchOnline)
        assertNull(source.mapOnline, "the map switch was not ticked")
        assertEquals(emptyList(), source.downloads)
    }

    /** A search switch already on is not written again; one left off is never written. */
    @Test
    fun theSearchSwitchIsWrittenOnlyWhenTickedAndOff() = runTest {
        val source = FakeSource(inputs(places = places(search = true)))
        val state = state(source)
        state.refresh()
        runCurrent()
        state.accept(SetupSheet.Choice(searchOnline = true, mapOnline = true))
        runCurrent()
        assertEquals(0, source.searchWrites)

        val other = FakeSource(inputs(places = places()))
        val second = state(other)
        second.refresh()
        runCurrent()
        second.accept(SetupSheet.Choice(mapOnline = true))
        runCurrent()
        assertEquals(0, other.searchWrites)
    }

    /** `mapOnlinePending`'s rule: a yes that did not store is tried again at the next read. */
    @Test
    fun aSearchSwitchThatDidNotStoreIsTriedAgain() = runTest {
        val source = FakeSource(inputs(places = places())).apply { searchLands = false }
        val state = state(source)
        state.refresh()
        runCurrent()
        state.accept(SetupSheet.Choice(searchOnline = true))
        runCurrent()
        assertEquals(1, source.searchWrites)
        assertNull(source.searchOnline)

        source.searchLands = true
        state.refresh()
        runCurrent()
        assertEquals(2, source.searchWrites)
        assertEquals(true, source.searchOnline)

        state.refresh()
        runCurrent()
        assertEquals(2, source.searchWrites, "stored: not written again")
    }

    /**
     * ⚠⚠ A yes lives in this process until it is stored, so *answered* is stored after it: a process
     * that ends in between finds the question open and asks again, and never loses the yes silently.
     */
    @Test
    fun theAnswerIsStoredOnlyAfterEverySwitchOfIt() = runTest {
        val source = FakeSource(inputs(places = places())).apply { searchLands = false }
        val state = state(source)
        state.refresh()
        runCurrent()
        state.accept(SetupSheet.Choice(features = setOf(Feature.SEARCH), searchOnline = true))
        runCurrent()
        assertEquals(1, source.asked.size, "the features do not wait for the switch")
        assertNull(state.sheet.value, "this run does not ask twice")
        assertEquals(0, source.answered, "the yes is not stored, so neither is the answer")

        val afterARestart = state(source)
        afterARestart.refresh()
        runCurrent()
        assertNotNull(afterARestart.sheet.value, "asked again")

        source.searchLands = true
        state.refresh()
        runCurrent()
        assertEquals(true, source.searchOnline)
        assertEquals(1, source.answered)
    }

    /** A backup yes that did not store holds the answer open as well. */
    @Test
    fun theAnswerIsStoredOnlyAfterBackup() = runTest {
        val source = FakeSource(inputs(backup = SetupSheet.Backup(enabled = false, videos = false))).apply { backUpLands = false }
        val state = state(source)
        state.refresh()
        runCurrent()
        state.accept(SetupSheet.Choice(backUp = true, videos = true))
        runCurrent()
        assertEquals(0, source.answered)

        source.backUpLands = true
        state.refresh()
        runCurrent()
        assertEquals(true, source.backedUp, "with videos, as asked")
        assertEquals(1, source.answered)
    }

    /** Two taps on *Done* before the sheet goes: the second must not clear the first one's yes. */
    @Test
    fun aSecondDoneKeepsTheFirstOnesYeses() = runTest {
        val source = FakeSource(inputs(places = places()))
        val state = state(source)
        state.refresh()
        runCurrent()
        val choice = SetupSheet.Choice(features = setOf(Feature.SEARCH), searchOnline = true)
        state.accept(choice)
        state.accept(choice)
        runCurrent()
        assertEquals(true, source.searchOnline)
        assertEquals(1, source.asked.size)
        assertEquals(1, source.answered)
    }

    /** The features too: the proxy has them before the question is closed, even past a read between. */
    @Test
    fun theAnswerIsStoredOnlyAfterTheProxyHasTheFeatures() = runTest {
        val source = FakeSource(inputs()).apply { setUpGate = kotlinx.coroutines.CompletableDeferred() }
        val state = state(source)
        state.refresh()
        runCurrent()
        state.accept(SetupSheet.Choice(features = setOf(Feature.SEARCH)))
        runCurrent()
        state.refresh()
        runCurrent()
        assertEquals(0, source.answered)

        source.setUpGate?.complete(Unit)
        runCurrent()
        assertEquals(1, source.answered)
        assertEquals(1, source.asked.size)
    }

    // §21: Apple Maps for the places map, on iOS and macOS.

    /** iOS's page: no regions, no map-online row (iOS streams no map), the Apple Maps and search rows. */
    private fun applePlaces(apple: Boolean? = false, search: Boolean? = false) = SetupSheet.Places(
        toDownload = emptyList(), mapsReady = false, mapOnline = null, searchOnline = search,
        mapOnlineHere = false, appleMaps = apple, appleMapsHere = true,
    )

    /** ⚠⚠ AP-D1: the sheet opens with Apple Maps chosen where it is offered and still off; nowhere else. */
    @Test
    fun appleMapsStartsChosenWhereItIsOffered_andNowhereElse() {
        val ios = SetupSheet.sheet(inputs(places = applePlaces()))!!
        assertEquals(SetupSheet.Choice(appleMaps = true), SetupSheet.firstChoice(ios))

        val android = SetupSheet.sheet(inputs(places = places()))!!
        assertEquals(SetupSheet.Choice(), SetupSheet.firstChoice(android), "Android starts every switch off")

        val noPage = SetupSheet.sheet(inputs())!!
        assertEquals(SetupSheet.Choice(), SetupSheet.firstChoice(noPage))
    }

    /**
     * ⚠⚠ A sheet read again keeps the user's answers: an unticked Apple Maps stays unticked, and only an
     * answer to a row the new sheet lacks is dropped. Untouched, Apple Maps follows the starting answer.
     */
    @Test
    fun aSheetReadAgainKeepsTheEdits_andDropsAnswersToRowsItLacks() {
        val apple = SetupSheet.sheet(inputs(places = applePlaces()))!!
        val untickedApple = SetupSheet.firstChoice(apple).copy(appleMaps = false, searchOnline = true)
        assertEquals(untickedApple, SetupSheet.carriedOver(untickedApple, appleMapsAnswered = true, sheet = apple))

        val untouched = SetupSheet.Choice()
        assertTrue(SetupSheet.carriedOver(untouched, appleMapsAnswered = false, sheet = apple).appleMaps)

        val noPage = SetupSheet.sheet(inputs())!!
        val gone = SetupSheet.carriedOver(SetupSheet.Choice(appleMaps = true, searchOnline = true), appleMapsAnswered = true, sheet = noPage)
        assertFalse(gone.appleMaps, "no page, no Apple Maps answer")
        assertFalse(gone.searchOnline, "no page, no search answer")

        val features = SetupSheet.Choice(features = setOf(Feature.SEARCH, Feature.PETS))
        val kept = SetupSheet.carriedOver(features, appleMapsAnswered = true, sheet = noPage).features
        assertEquals(features.features intersect noPage.rows.map { it.feature }.toSet(), kept)
    }

    /**
     * ⚠⚠ §21: a phone that runs none of the model features (iOS without on-device AI) still gets its
     * *Places* page: no rows, though its model catalog cannot be read. With features here, an unread
     * catalog is still unknown, so no sheet.
     */
    @Test
    fun aPhoneWithoutOnDeviceAiGetsThePlacesPageAlone() {
        val none = InferenceCapability.entries.toSet()
        val bare = SetupSheet.Inputs(false, null, null, null, null, notHere = none, places = applePlaces())
        assertEquals(emptyList(), SetupSheet.rows(bare))
        val sheet = SetupSheet.sheet(bare)!!
        assertEquals(emptyList(), sheet.rows)
        assertNotNull(sheet.places)
        assertEquals(SetupSheet.Choice(appleMaps = true), SetupSheet.firstChoice(sheet))

        assertNull(SetupSheet.sheet(bare.copy(places = null)), "nothing to ask: no sheet")
        assertNull(SetupSheet.sheet(bare.copy(places = applePlaces(apple = true, search = true))), "all on: no sheet")
        assertNull(SetupSheet.sheet(inputs(catalog = null, places = applePlaces())), "features here, catalog unknown")
    }

    /** A page that draws no map-online row is not unknown for lacking it; an unread Apple Maps row is. */
    @Test
    fun theApplePageNeedsItsOwnRowsRead_notTheMapOnlineSwitch() {
        assertNotNull(SetupSheet.sheet(inputs(places = applePlaces()))?.places)
        assertNull(SetupSheet.sheet(inputs(places = applePlaces(apple = null)))?.places, "Apple Maps unread")
        assertNull(SetupSheet.sheet(inputs(places = applePlaces(search = null)))?.places, "search unread")
        assertNull(SetupSheet.sheet(allOnHere().copy(places = applePlaces(apple = true, search = true))), "every row on")
        assertNotNull(SetupSheet.sheet(allOnHere().copy(places = applePlaces(apple = false, search = true)))?.places)
    }

    /** *Done* with Apple Maps still chosen writes it; a choice left at its start but unticked writes nothing. */
    @Test
    fun doneWithAppleMapsChosenWritesIt_andUntickedWritesNothing() = runTest {
        val source = FakeSource(inputs(places = applePlaces()))
        val state = state(source)
        state.refresh()
        runCurrent()
        assertFalse(SetupSheet.Choice(appleMaps = true).isEmpty, "Apple Maps alone is not Skip")
        state.accept(SetupSheet.Choice(appleMaps = true))
        runCurrent()
        assertEquals(true, source.appleMaps)
        assertNull(source.mapOnline)

        val other = FakeSource(inputs(places = applePlaces()))
        val second = state(other)
        second.refresh()
        runCurrent()
        second.accept(SetupSheet.Choice(searchOnline = true))
        runCurrent()
        assertEquals(0, other.appleWrites, "the user turned Apple Maps off on the page")
        assertNull(other.appleMaps)
    }

    /** ⚠⚠ Skip answers nothing for the user: the pre-selection is never stored. */
    @Test
    fun skipNeverWritesTheAppleMapsPreSelection() = runTest {
        val source = FakeSource(inputs(places = applePlaces()))
        val state = state(source)
        state.refresh()
        runCurrent()
        state.skip()
        runCurrent()
        assertEquals(0, source.appleWrites)
    }

    /**
     * ⚠ A page read again with one switch unread (`known` false) keeps the page that is up: on a phone with
     * no feature rows, losing it would leave a Continue that only skips, and Apple Maps never offered.
     */
    @Test
    fun aPlacesPageReadAgainWithAnUnreadSwitchStaysUp() = runTest {
        val none = InferenceCapability.entries.toSet()
        val up = SetupSheet.Inputs(false, null, null, null, null, notHere = none, places = applePlaces())
        val source = FakeSource(up)
        val state = state(source)
        state.refresh()
        runCurrent()
        assertNotNull(state.sheet.value?.places)

        source.inputs = up.copy(places = applePlaces(search = null))
        state.refresh()
        runCurrent()
        assertNotNull(state.sheet.value?.places, "a transient unread switch keeps the page")
    }

    /** `mapOnlinePending`'s rule: a yes that did not store is tried again at the next read. */
    @Test
    fun anAppleMapsYesThatDidNotStoreIsTriedAgain() = runTest {
        val source = FakeSource(inputs(places = applePlaces())).apply { appleLands = false }
        val state = state(source)
        state.refresh()
        runCurrent()
        state.accept(SetupSheet.Choice(appleMaps = true))
        runCurrent()
        assertNull(source.appleMaps)
        source.appleLands = true
        state.refresh()
        runCurrent()
        assertEquals(true, source.appleMaps)
        assertEquals(2, source.appleWrites)
    }
}
