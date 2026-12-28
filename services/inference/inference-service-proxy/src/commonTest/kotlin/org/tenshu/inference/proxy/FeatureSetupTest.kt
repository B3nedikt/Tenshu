package org.tenshu.inference.proxy

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.tenshu.preference.BooleanAdapter
import org.tenshu.inference.IndexingPaused
import org.tenshu.core.Data
import org.tenshu.core.TenshuException
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.inference.FeatureSetupState.Phases
import org.tenshu.inference.FeatureSetupState.Reasons
import org.tenshu.inference.IndexPassRefused
import org.tenshu.inference.InferenceCapability
import org.tenshu.inference.ModelUnavailable
import org.tenshu.inference.StartDocumentIndexPass
import org.tenshu.inference.StartMediaIndexPass
import org.tenshu.inference.common.inferenceServiceCommonModule
import org.tenshu.inference.proxy.catalog.DownloadDisk
import org.tenshu.inference.proxy.catalog.DownloadFixtures
import org.tenshu.inference.proxy.catalog.InstalledModelData
import org.tenshu.inference.proxy.catalog.ModelCatalogData
import org.tenshu.inference.proxy.catalog.ModelCatalogSource
import org.tenshu.inference.proxy.catalog.ModelDownloadProgressHolder
import org.tenshu.inference.proxy.catalog.ModelDownloader
import org.tenshu.inference.proxy.catalog.ModelStorageInsufficientException
import org.tenshu.inference.proxy.catalog.ModelStore
import org.tenshu.preference.DeviceSetting
import org.tenshu.preference.RealmSetting
import org.tenshu.preference.common.preferenceServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `photos-feature-onboarding.md` §5 (OB-2): the user's yes, done by the proxy. */
class FeatureSetupTest {

    private val device = "device-a"
    private val caller = "app.tenshu.photos"
    private val search = InferenceCapability.SEMANTIC_IMAGE_SEARCH
    private val ocr = InferenceCapability.TEXT_IN_IMAGES
    private val documents = InferenceCapability.TEXT_IN_DOCUMENTS

    private val siglip = DownloadFixtures.entry()
    private val ocrModel = siglip.copy(modelId = "ppocr", capabilities = listOf(ocr))

    /** A pass that went through the whole library, as the runner ends one. */
    private fun IndexProgressHolder.endWhole() {
        completed()
        finish()
    }

    /** Each download waits for its gate; a gate completed with an exception fails it. */
    private class GatedDownloader : ModelDownloader {
        val asked = mutableListOf<Pair<String, Boolean>>()
        val gates = mutableMapOf<String, CompletableDeferred<Unit>>()

        override suspend fun download(modelId: String): InstalledModelData = download(modelId, false)

        override suspend fun download(modelId: String, allowsCellular: Boolean): InstalledModelData {
            asked += modelId to allowsCellular
            gates.getOrPut(modelId) { CompletableDeferred() }.await()
            return InstalledModelData(modelId, 1, emptyList(), 1, "licence")
        }

        override suspend fun isDownloading(modelId: String): Boolean = modelId in gates
    }

    /** Stands in for both *Index now* operations: counts the starts, and refuses with [refusal] if set. */
    private class Passes {
        val started = mutableListOf<String>()
        val callers = mutableListOf<String?>()
        var refusal: String? = null
        var onStart: () -> Unit = {}

        fun implementation(id: String) = object : AsyncOperationImplementation {
            override suspend fun <T : Data?> execute(
                sessionContext: SessionContext,
                operationContext: OperationContext?,
                implementationFactory: OperationImplementationFactory,
                caller: Any?,
                params: Map<String, Data>?,
            ): T {
                started += id
                callers += sessionContext.clientId
                onStart()
                refusal?.let { throw TenshuException(IndexPassRefused.create(sessionContext.context, it, "refused")) }
                @Suppress("UNCHECKED_CAST")
                return null as T
            }
        }
    }

    private inner class Fixture(
        scope: TestScope,
        models: List<org.tenshu.inference.proxy.catalog.ModelEntryData>? = listOf(siglip, ocrModel),
        installed: List<String> = emptyList(),
        runsWithoutModel: (InferenceCapability) -> Boolean = { false },
        inFront: Boolean? = null,
        attested: Boolean = true,
        withMediaProgress: Boolean = false,
        servedHere: (InferenceCapability) -> Boolean = { true },
        deviceAllows: () -> Boolean = { true },
        mediaPassQueued: () -> Boolean = { false },
        servesDocuments: Boolean = true,
        offerable: (InferenceCapability) -> Boolean = { it.offerableInOnboarding },
    ) {
        val downloader = GatedDownloader()
        val passes = Passes()
        val told = mutableListOf<Pair<String, List<InferenceCapability>>>()
        val saved = mutableListOf<String>()
        val mediaProgress = if (withMediaProgress) IndexProgressHolder() else null
        val proxy = TestProxy(
            schemaRegistry = createCoreTestRegistry().apply {
                registerConfig(preferenceServiceCommonModule)
                registerConfig(inferenceServiceCommonModule)
            },
            implementationFactoryOverride = { id, _ ->
                when {
                    id == StartMediaIndexPass.ID -> passes.implementation(id)
                    id == StartDocumentIndexPass.ID && servesDocuments -> passes.implementation(id)
                    else -> null
                }
            },
        )
        private val real = DownloadFixtures.storeOver(DownloadDisk())
        private val store = object : ModelStore by real {
            override fun installed(): List<InstalledModelData> = installed.map { InstalledModelData(it, 1, emptyList(), 1, "licence") }
        }
        val setup = FeatureSetup(
            catalogSource = ModelCatalogSource { models?.let { ModelCatalogData(1, "2026-12-18", it) } },
            store = store,
            downloader = downloader,
            downloadProgress = ModelDownloadProgressHolder(),
            deviceId = { device },
            scope = scope.backgroundScope,
            isAttested = { attested },
            runsWithoutModel = runsWithoutModel,
            servedHere = servedHere,
            deviceAllows = deviceAllows,
            mediaPassQueued = { mediaPassQueued() },
            mediaProgress = mediaProgress,
            notifier = { callerId, capabilities -> told += callerId to capabilities },
            callerInFront = { inFront },
            offerable = offerable,
            save = { session, row ->
                saved += when (row) {
                    is RealmSetting -> "realm:${row.preferenceId.get()}"
                    is DeviceSetting -> "device:${row.preferenceId.get()}"
                    else -> "other"
                }
                session.saveData(row)
            },
        )

        suspend fun setUp(vararg capabilities: InferenceCapability, allowsCellular: Boolean = false, by: String? = caller) =
            setup.setUp(proxy.sessionContext, by, capabilities.toList(), allowsCellular)

        fun consented(capability: InferenceCapability) = proxy.sessionContext.hasInferenceConsent(capability, device)

        fun phaseOf(capability: InferenceCapability) = setup.snapshot().single { it.capability == capability }.phase
    }

    /** ⚠⚠ The prerequisite's consent before the feature's: either way round, a feature on over an off prerequisite reads nothing. */
    @Test
    fun aFeatureIsConsentedWithItsPrerequisiteAndItsModelsAreAskedForWithTheChoice() = runTest {
        val f = Fixture(this)

        val rows = f.setUp(ocr, allowsCellular = true)
        runCurrent()

        assertEquals(listOf(Phases.QUEUED), rows.map { it.phase })
        assertTrue(f.consented(ocr))
        assertTrue(f.consented(documents), "the prerequisite was not turned on")
        assertEquals(
            listOf(
                "realm:${documents.realmConsent.id}", "device:${documents.deviceConsent.id}",
                "realm:${ocr.realmConsent.id}", "device:${ocr.deviceConsent.id}",
            ),
            f.saved,
            "prerequisite before feature, realm before device",
        )
        assertEquals(listOf("ppocr" to true), f.downloader.asked)
        assertEquals(Phases.DOWNLOADING, f.phaseOf(ocr))
        assertEquals(listOf(caller to listOf(ocr)), f.told)
    }

    /** The first pass waits for the last model, then runs once through the feature's own *Index now*. */
    @Test
    fun theFirstPassStartsOnceTheModelsAreInstalled() = runTest {
        val f = Fixture(this)
        f.setUp(search)
        runCurrent()
        assertEquals(emptyList(), f.passes.started)

        f.downloader.gates.getValue(siglip.modelId).complete(Unit)
        runCurrent()

        assertEquals(listOf(StartMediaIndexPass.ID), f.passes.started)
        assertEquals(Phases.DONE, f.phaseOf(search))
        assertEquals(listOf<String?>(org.tenshu.core.common.proxy.ClientRegistry.SYSTEM_CLIENT_ID), f.passes.callers, "the pass ran on the asking session")
    }

    /** ⚠⚠ The op only starts a pass; *done* waits for one to finish, and a pass that is running shows its files. */
    @Test
    fun theSetupIsDoneOnlyOnceAPassHasFinished() = runTest {
        val f = Fixture(this, installed = listOf(siglip.modelId), withMediaProgress = true)
        f.setUp(search)
        runCurrent()
        assertEquals(Phases.INDEXING, f.phaseOf(search))

        f.mediaProgress!!.start(total = 40)
        f.mediaProgress.advance(done = 7)
        val running = f.setup.snapshot().single()
        assertEquals(7L to 40L, running.indexedFiles to running.totalFiles)

        f.mediaProgress.endWhole()
        runCurrent()
        assertEquals(Phases.DONE, f.phaseOf(search))
    }

    /** A refusal other than the user's pause is a failure that says why, never *done*. */
    @Test
    fun aPassRefusedForAnotherReasonFails() = runTest {
        val f = Fixture(this, installed = listOf(siglip.modelId))
        f.passes.refusal = IndexPassRefused.Reasons.NO_CONSENT

        f.setUp(search)
        runCurrent()

        val row = f.setup.snapshot().single()
        assertEquals(Phases.FAILED to IndexPassRefused.Reasons.NO_CONSENT, row.phase to row.reason)
    }

    /**
     * ⚠⚠ A backend that is not there yet right after its model landed (iOS compiles and checks a CoreML
     * model first) is waited for: the pass is asked again, and starts once the backend is there. Pets on an
     * iPhone otherwise read *Couldn't finish* with both models downloaded (§21.5).
     */
    @Test
    fun aBackendStillPreparingIsWaitedFor_thenThePassStarts() = runTest {
        val f = Fixture(this, installed = listOf(siglip.modelId))
        f.passes.refusal = IndexPassRefused.Reasons.NO_BACKEND

        f.setUp(search)
        runCurrent()
        assertEquals(Phases.INDEXING, f.phaseOf(search), "not failed while the backend may still come")
        assertEquals(IndexPassRefused.Reasons.NO_BACKEND, f.setup.snapshot().single().reason, "says what it waits for")

        advanceTimeBy(10_000)
        f.passes.refusal = null
        advanceTimeBy(FeatureSetup.BACKEND_RETRY_MS + 1)
        assertEquals(Phases.DONE, f.phaseOf(search))
        assertTrue(f.passes.started.size >= 2, "asked again: ${f.passes.started}")
    }

    /**
     * ⚠⚠ *Index now* starts once any model is there. A setup whose OWN model is still preparing asks for no
     * pass yet: that one would read every photo without it, and the setup would say *done*.
     */
    @Test
    fun aPassIsNotAskedForBeforeTheFeaturesOwnModelServes() = runTest {
        var served = false
        val f = Fixture(this, installed = listOf(siglip.modelId), withMediaProgress = true, servedHere = { served })

        f.setUp(search)
        advanceTimeBy(60_000)
        assertEquals(emptyList(), f.passes.started, "no pass without the model")
        f.setup.snapshot().single().let { assertEquals(Phases.INDEXING to IndexPassRefused.Reasons.NO_BACKEND, it.phase to it.reason) }

        served = true
        advanceTimeBy(FeatureSetup.BACKEND_RETRY_MS + 1)
        assertEquals(listOf(StartMediaIndexPass.ID), f.passes.started)
    }

    /** ⚠⚠ A pass already running when the model lands began without it: this setup waits it out, then asks for its own. */
    @Test
    fun aPassThatBeganBeforeTheModelLandedIsNotThisSetupsPass() = runTest {
        val f = Fixture(this, withMediaProgress = true)
        f.setUp(search)
        runCurrent()
        f.mediaProgress!!.start(100)
        f.downloader.gates.getValue(siglip.modelId).complete(Unit)
        advanceTimeBy(60_000)
        assertEquals(emptyList(), f.passes.started, "the older pass is not joined")
        f.setup.snapshot().single().let { assertEquals(Phases.INDEXING to 100L, it.phase to it.totalFiles, "its count shows meanwhile") }

        f.mediaProgress.endWhole()
        advanceTimeBy(FeatureSetup.BACKEND_RETRY_MS + 1)
        assertEquals(listOf(StartMediaIndexPass.ID), f.passes.started)
        assertEquals(Phases.INDEXING, f.phaseOf(search))

        f.mediaProgress.endWhole()
        runCurrent()
        assertEquals(Phases.DONE, f.phaseOf(search))
    }

    /** A pass another feature finished while this one waited for its backend does not end this one. */
    @Test
    fun aPassThatEndedDuringTheWaitIsNotThisSetupsPass() = runTest {
        val f = Fixture(this, installed = listOf(siglip.modelId), withMediaProgress = true)
        f.passes.refusal = IndexPassRefused.Reasons.NO_BACKEND

        f.setUp(search)
        runCurrent()
        f.mediaProgress!!.endWhole()
        runCurrent()
        f.passes.refusal = null
        advanceTimeBy(FeatureSetup.BACKEND_RETRY_MS + 1)
        assertEquals(Phases.INDEXING, f.phaseOf(search), "started, its own pass not finished yet")

        f.mediaProgress.endWhole()
        runCurrent()
        assertEquals(Phases.DONE, f.phaseOf(search))
    }

    /** ...but not forever: a backend that never comes is a failure that says why. */
    @Test
    fun aBackendThatNeverComesFailsOnceTheWaitIsOver() = runTest {
        val f = Fixture(this, installed = listOf(siglip.modelId))
        f.passes.refusal = IndexPassRefused.Reasons.NO_BACKEND

        f.setUp(search)
        advanceTimeBy(FeatureSetup.BACKEND_SETTLE_MS + FeatureSetup.BACKEND_RETRY_MS + 1)

        val row = f.setup.snapshot().single()
        assertEquals(Phases.FAILED to IndexPassRefused.Reasons.NO_BACKEND, row.phase to row.reason)
    }

    /** A device not ready now (battery low) keeps the setup *indexing* until a pass has run. */
    @Test
    fun aPassTheDeviceDefersKeepsTheSetupIndexing() = runTest {
        val f = Fixture(this, installed = listOf(siglip.modelId), withMediaProgress = true)
        f.passes.refusal = IndexPassRefused.Reasons.NOT_READY

        f.setUp(search)
        runCurrent()
        assertEquals(Phases.INDEXING, f.phaseOf(search))

        f.mediaProgress!!.endWhole()
        runCurrent()
        assertEquals(Phases.DONE, f.phaseOf(search))
    }

    /**
     * ⚠⚠ ...and asks again by itself: nothing else starts this pass, so a setup refused once (a phone warm
     * from preparing its models) otherwise stays *indexing* for good with no photo read.
     */
    @Test
    fun aPassTheDeviceDefersStartsOnceTheDeviceAllowsIt() = runTest {
        val f = Fixture(this, installed = listOf(siglip.modelId), withMediaProgress = true)
        f.passes.refusal = IndexPassRefused.Reasons.NOT_READY

        f.setUp(search)
        advanceTimeBy(3 * FeatureSetup.DEVICE_RETRY_MS + 1)
        f.setup.snapshot().single().let {
            assertEquals(Phases.INDEXING to IndexPassRefused.Reasons.NOT_READY, it.phase to it.reason, "waiting, and says why")
        }

        f.passes.refusal = null
        val refused = f.passes.started.size
        advanceTimeBy(FeatureSetup.DEVICE_RETRY_MS + 1)
        assertEquals(refused + 1, f.passes.started.size, "asked again")
        f.setup.snapshot().single().let { assertEquals(Phases.INDEXING to "", it.phase to it.reason) }

        advanceTimeBy(3 * FeatureSetup.DEVICE_RETRY_MS)
        assertEquals(refused + 1, f.passes.started.size, "started once, not again while it runs")
        f.mediaProgress!!.endWhole()
        runCurrent()
        assertEquals(Phases.DONE, f.phaseOf(search))
    }

    /** ⚠⚠ A batch of new arrivals, or a pass the heat stopped, ends too: neither is this setup's first pass. */
    @Test
    fun aPassThatEndsShortWhileTheDeviceDefersIsNotThisSetupsPass() = runTest {
        val f = Fixture(this, installed = listOf(siglip.modelId), withMediaProgress = true)
        f.passes.refusal = IndexPassRefused.Reasons.NOT_READY
        f.setUp(search)
        runCurrent()

        f.mediaProgress!!.finish()
        runCurrent()
        assertEquals(Phases.INDEXING, f.phaseOf(search))

        f.passes.refusal = null
        val refused = f.passes.started.size
        advanceTimeBy(FeatureSetup.DEVICE_RETRY_MS + 1)
        assertEquals(refused + 1, f.passes.started.size, "its own pass is still asked for")
    }

    /** ⚠⚠ A first pass the device stopped half-way (heat, the app left) goes on once the device allows it, however often. */
    @Test
    fun aFirstPassTheDeviceStoppedGoesOnOnceItIsAllowed() = runTest {
        var allows = true
        val f = Fixture(this, installed = listOf(siglip.modelId), withMediaProgress = true, deviceAllows = { allows })
        f.setUp(search)
        runCurrent()

        repeat(8) { time ->
            allows = false
            f.passes.refusal = IndexPassRefused.Reasons.NOT_READY
            f.mediaProgress!!.finish()
            advanceTimeBy(FeatureSetup.BACKEND_RETRY_MS + 1)
            f.setup.snapshot().single().let { assertEquals(Phases.INDEXING to IndexPassRefused.Reasons.NOT_READY, it.phase to it.reason, "stop $time") }

            allows = true
            f.passes.refusal = null
            val before = f.passes.started.size
            advanceTimeBy(FeatureSetup.DEVICE_RETRY_MS + 1)
            assertEquals(before + 1, f.passes.started.size, "goes on after stop $time")
        }
        f.mediaProgress!!.endWhole()
        runCurrent()
        assertEquals(Phases.DONE, f.phaseOf(search))
    }

    /** ⚠⚠ Stopped while the device allows it: by the user, or for low memory. Only a press starts that again. */
    @Test
    fun aFirstPassStoppedOnPurposeIsNotStartedAgain() = runTest {
        val f = Fixture(this, installed = listOf(siglip.modelId), withMediaProgress = true, deviceAllows = { true })
        f.setUp(search)
        runCurrent()

        f.mediaProgress!!.finish()
        advanceTimeBy(600_000)

        assertEquals(Phases.DONE, f.phaseOf(search))
        assertEquals(1, f.passes.started.size)
    }

    /** ⚠⚠ Android stops a job for its own reasons and runs it again: the setup follows it across the gap. */
    @Test
    fun aPassTheSystemPutBackInItsQueueIsStillFollowed() = runTest {
        val f = Fixture(this, installed = listOf(siglip.modelId), withMediaProgress = true, mediaPassQueued = { true })
        f.setUp(search)
        runCurrent()

        f.mediaProgress!!.start(100)
        f.mediaProgress.finish()
        advanceTimeBy(600_000)
        assertEquals(Phases.INDEXING, f.phaseOf(search), "stopped, and queued to run again")

        f.mediaProgress.start(100)
        advanceTimeBy(600_000)
        f.mediaProgress.endWhole()
        advanceTimeBy(FeatureSetup.DEVICE_RETRY_MS + 1)
        assertEquals(Phases.DONE, f.phaseOf(search))
        assertEquals(1, f.passes.started.size, "the system ran it again, not the setup")
    }

    /** ⚠ A queued job that is cancelled before it runs again never reports an end. */
    @Test
    fun aQueuedPassCancelledBeforeItRunsAgainEndsTheSetup() = runTest {
        var queued = true
        val f = Fixture(this, installed = listOf(siglip.modelId), withMediaProgress = true, mediaPassQueued = { queued })
        f.setUp(search)
        runCurrent()
        f.mediaProgress!!.finish()
        advanceTimeBy(60_000)
        assertEquals(Phases.INDEXING, f.phaseOf(search))

        queued = false
        advanceTimeBy(FeatureSetup.DEVICE_RETRY_MS + 1)
        assertEquals(Phases.DONE, f.phaseOf(search))
    }

    /** ⚠ Paused half-way, by the strip's own button: the line stays, for its Resume. */
    @Test
    fun aFirstPassPausedHalfWayLeavesTheSetupPaused() = runTest {
        val f = Fixture(this, installed = listOf(siglip.modelId), withMediaProgress = true)
        f.setUp(search)
        runCurrent()

        f.proxy.sessionContext.saveData(
            DeviceSetting.create(f.proxy.sessionContext.context, device, IndexingPaused.id, BooleanAdapter.toData(true, f.proxy.sessionContext.context)),
        )
        f.mediaProgress!!.finish()
        advanceTimeBy(FeatureSetup.BACKEND_RETRY_MS + 1)

        assertEquals(Phases.PAUSED, f.phaseOf(search))
        assertEquals(1, f.passes.started.size)
    }

    /** ⚠ A pass running before this feature was switched on covered only part of the library for it. */
    @Test
    fun aRunningPassIsWaitedOut_evenWithTheModelAlreadyHere() = runTest {
        val f = Fixture(this, installed = listOf(siglip.modelId), withMediaProgress = true)
        f.mediaProgress!!.start(100)
        f.setUp(search)
        runCurrent()
        assertEquals(emptyList(), f.passes.started)

        f.mediaProgress.endWhole()
        advanceTimeBy(FeatureSetup.BACKEND_RETRY_MS + 1)
        assertEquals(listOf(StartMediaIndexPass.ID), f.passes.started)
        assertEquals(Phases.INDEXING, f.phaseOf(search))
    }

    /** The start may replace a running automatic pass, whose end is not this one's: the setup follows its own. */
    @Test
    fun thePassThisOneReplacedDoesNotEndTheSetup() = runTest {
        val f = Fixture(this, installed = listOf(siglip.modelId), withMediaProgress = true)
        f.passes.onStart = { f.mediaProgress!!.finish(); f.mediaProgress.start(10) }
        f.setUp(search)
        advanceTimeBy(60_000)
        assertEquals(Phases.INDEXING, f.phaseOf(search))

        f.mediaProgress!!.endWhole()
        runCurrent()
        assertEquals(Phases.DONE, f.phaseOf(search))
        assertEquals(1, f.passes.started.size)
    }

    /** A second press while the first is under way joins it: one download, one pass. */
    @Test
    fun aSecondPressJoinsTheSetupUnderWay() = runTest {
        val f = Fixture(this)
        f.setUp(search)
        runCurrent()

        val again = f.setUp(search, allowsCellular = true)
        runCurrent()

        assertEquals(listOf(Phases.DOWNLOADING), again.map { it.phase })
        assertEquals(listOf(siglip.modelId to false), f.downloader.asked)
    }

    /** *Search inside documents* needs no model, only the document index this device serves. */
    @Test
    fun documentsNeedOnlyTheIndex() = runTest {
        val f = Fixture(this, models = listOf(siglip))
        f.setUp(documents)
        runCurrent()
        assertTrue(f.consented(documents))
        assertEquals(listOf(StartDocumentIndexPass.ID), f.passes.started)

        val noIndex = Fixture(this, models = listOf(siglip), servesDocuments = false)
        assertEquals(listOf(Reasons.NOTHING_HERE), noIndex.setUp(documents).map { it.reason })
    }

    @Test
    fun aModelAlreadyHereIsNotFetchedAgainAndThePassStartsAtOnce() = runTest {
        val f = Fixture(this, installed = listOf(siglip.modelId))

        f.setUp(search)
        runCurrent()

        assertEquals(emptyList(), f.downloader.asked)
        assertEquals(listOf(StartMediaIndexPass.ID), f.passes.started)
        assertEquals(Phases.DONE, f.phaseOf(search))
    }

    /** ⚠⚠ OB-D6: what is not offered at first run is refused, and nothing at all is written for it. */
    @Test
    fun aFeatureNotOfferedAtFirstRunIsRefusedAndNothingIsWritten() = runTest {
        val f = Fixture(
            this,
            models = listOf(siglip.copy(capabilities = listOf(InferenceCapability.PET_RECOGNITION))),
            offerable = { it != InferenceCapability.PET_RECOGNITION },
        )

        val rows = f.setUp(InferenceCapability.PET_RECOGNITION)
        runCurrent()

        assertEquals(listOf(Phases.REFUSED to Reasons.NOT_OFFERABLE), rows.map { it.phase to it.reason })
        assertFalse(f.consented(InferenceCapability.PET_RECOGNITION))
        assertEquals(emptyList(), f.downloader.asked)
        assertEquals(emptyList(), f.told)
    }

    /** ⚠⚠ A caller with no id, or one the transport did not attest (a desktop `unattested-…` peer), sets nothing up. */
    @Test
    fun anUnknownCallerSetsNothingUp() = runTest {
        val f = Fixture(this)
        assertEquals(listOf(Reasons.UNKNOWN_CALLER), f.setUp(search, by = null).map { it.reason })

        val unattested = Fixture(this, attested = false)
        assertEquals(listOf(Reasons.UNKNOWN_CALLER), unattested.setUp(search, by = "unattested-1").map { it.reason })
        runCurrent()

        assertFalse(f.consented(search))
        assertFalse(unattested.consented(search))
        assertEquals(emptyList(), f.downloader.asked + unattested.downloader.asked)
    }

    /** ⚠⚠ Where the platform can tell, a caller not in front sets nothing up; where it cannot, the press counts. */
    @Test
    fun aCallerKnownNotToBeInFrontSetsNothingUp() = runTest {
        val behind = Fixture(this, inFront = false)
        assertEquals(listOf(Reasons.NOT_IN_FRONT), behind.setUp(search).map { it.reason })
        assertFalse(behind.consented(search))

        val unknown = Fixture(this, inFront = null)
        assertEquals(listOf(Phases.QUEUED), unknown.setUp(search).map { it.phase })
    }

    /** A feature with no model here, and none needed, is not consented to: there would be nothing to show for it. */
    @Test
    fun aFeatureWithNothingToSetUpHereIsRefused() = runTest {
        val f = Fixture(this, models = listOf(siglip))

        val rows = f.setUp(ocr)

        assertEquals(listOf(Phases.REFUSED to Reasons.NOTHING_HERE), rows.map { it.phase to it.reason })
        assertFalse(f.consented(ocr))
    }

    /** A platform that reads text itself needs no download: consented, and its pass starts. */
    @Test
    fun aFeatureThatRunsWithoutAModelIsConsentedAndIndexed() = runTest {
        val f = Fixture(this, models = listOf(siglip), runsWithoutModel = { it == ocr })

        f.setUp(ocr)
        runCurrent()

        assertTrue(f.consented(ocr))
        assertEquals(listOf(StartDocumentIndexPass.ID), f.passes.started)
    }

    @Test
    fun aDownloadThatFailsSaysWhyAndStartsNoPass() = runTest {
        val f = Fixture(this)
        f.setUp(search)
        runCurrent()

        f.downloader.gates.getValue(siglip.modelId).completeExceptionally(ModelStorageInsufficientException(10L, 1L))
        runCurrent()

        val row = f.setup.snapshot().single()
        assertEquals(Phases.FAILED to ModelUnavailable.Reasons.NOT_ENOUGH_SPACE, row.phase to row.reason)
        assertEquals(emptyList(), f.passes.started)
    }

    /** The user's own pause wins: the setup says *paused*, not *done*. */
    @Test
    fun aPausedDeviceLeavesTheSetupPaused() = runTest {
        val f = Fixture(this, installed = listOf(siglip.modelId))
        f.passes.refusal = IndexPassRefused.Reasons.PAUSED

        f.setUp(search)
        runCurrent()

        assertEquals(Phases.PAUSED, f.phaseOf(search))
    }

    /** No catalog to read: the setup fails before anything is written. */
    @Test
    fun withNoCatalogNothingIsWritten() = runTest {
        val f = Fixture(this, models = null)

        val rows = f.setUp(search)

        assertEquals(listOf(Phases.FAILED to ModelUnavailable.Reasons.NO_CATALOG), rows.map { it.phase to it.reason })
        assertFalse(f.consented(search))
    }
}
