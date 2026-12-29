package app.tenshu.photos.ui.setup

import app.tenshu.ingest.DeviceIdentity
import app.tenshu.ingest.backup.BackupPreferences
import app.tenshu.ingest.backup.MediaSourceProvider
import app.tenshu.photos.data.syncConnectivity
import app.tenshu.photos.settings.PhotosPreferences
import app.tenshu.photos.settings.PlaceSearchOnlineSettings
import app.tenshu.photos.settings.PlacesAppleMapsSettings
import app.tenshu.photos.settings.PlacesMapOnlineSettings
import app.tenshu.photos.settings.stored
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.common.util.runCatchingCancellable
import org.tenshu.core.getOrNull
import org.tenshu.inference.FeatureSetupState
import org.tenshu.inference.IndexingPaused
import org.tenshu.inference.InferenceCapability
import org.tenshu.inference.availableModels
import org.tenshu.inference.capabilityIds
import org.tenshu.inference.client.inferenceService
import org.tenshu.inference.featureSetups
import org.tenshu.inference.installedModels
import org.tenshu.inference.setUpFeatures
import org.tenshu.preference.client.preferenceService
import org.tenshu.preference.client.readOnceForDeviceOrNull
import org.tenshu.preference.client.readOnceOrNull
import org.tenshu.preference.client.setForDevice
import org.tenshu.sync.SyncHealthStatus
import org.tenshu.sync.client.syncService
import org.tenshu.sync.getSyncStatus
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** One feature's setup as the proxy reports it (`featureSetups`, OB-2). */
data class SetupProgress(
    val capability: InferenceCapability,
    val phase: String,
    val reason: String,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val indexedFiles: Long,
    val totalFiles: Long,
) {
    val underWay: Boolean get() = phase in UNDER_WAY

    companion object {
        val UNDER_WAY: Set<String> = setOf(
            FeatureSetupState.Phases.QUEUED,
            FeatureSetupState.Phases.DOWNLOADING,
            FeatureSetupState.Phases.INDEXING,
        )
    }
}

/** What *Continue* got back. */
sealed interface SetUpOutcome {
    /** The proxy took it: these rows follow it. */
    data class Started(val rows: List<SetupProgress>) : SetUpOutcome

    /** ⚠ The proxy did not answer the op (an older Control, or none): the topic route instead (§5). */
    data object NotServed : SetUpOutcome
}

/** The library's map regions for the *Places* page (OB-D8). */
data class PlacesRegions(
    /** Catalog regions covering the library that no installed region covers yet. */
    val toDownload: List<SetupSheet.MapRegion>,
    /** A catalog region covers the library and every such part is installed already. */
    val ready: Boolean,
)

/**
 * Where the *Places* page's maps come from (OB-D8): which catalog regions cover the library, worked out
 * on this device from the photos' coordinates, and their download through Control's region delivery.
 * Bound only where Photos draws a places map.
 */
interface PlacesSetupSource {
    /**
     * The regions covering the library. ⚠ None to offer is never a reason to drop the page, whatever the
     * cause (no located photo yet, a library or a catalog that could not be read): the page's switches need
     * none, and the sheet is met at the start, when a library is empty or still arriving (§24).
     */
    suspend fun regions(): PlacesRegions

    /** This device was paired anew: whatever was remembered of the library before is another realm's. */
    fun forget() {}

    /** Downloads [regionId] into Control, reporting bytes written so far; `true` once installed. */
    suspend fun download(regionId: String, allowsCellular: Boolean, onBytes: (Long) -> Unit): Boolean
}

/** The strip's map line: the regions *Download maps* asked for, while they download or once one failed. */
data class MapsDownload(val downloadedBytes: Long, val totalBytes: Long, val failed: Boolean = false)

/** Reads what the sheet needs and does what it asks. */
interface SetupSheetSource {
    /** This device's id, or `null` while unknown. ⚠ A new pairing gives this device a new one. */
    suspend fun device(): String? = null

    /** Drops what was remembered for the device this one was before. */
    fun forget() {}

    /** The realm became readable: unlocked, or first heard of. A cue to read again. */
    fun realmOpened(): Flow<Unit> = emptyFlow()

    suspend fun inputs(): SetupSheet.Inputs

    /** `true` once the answer is stored; `false` is tried again at the next read. */
    suspend fun markAnswered(): Boolean

    suspend fun setUp(capabilities: List<InferenceCapability>, allowsCellular: Boolean): SetUpOutcome

    /**
     * Turns backup on, every gallery folder if none was chosen, videos as asked. `true` once stored, and
     * where Photos does not back up.
     */
    suspend fun backUp(videos: Boolean): Boolean

    /** The setups the proxy follows, or `null` when that cannot be read. */
    suspend fun progress(): List<SetupProgress>?

    suspend fun setIndexingPaused(paused: Boolean)

    /** Downloads [regions] one after another; [onBytes] is the running total. `true` when all landed. */
    suspend fun downloadMaps(regions: List<SetupSheet.MapRegion>, allowsCellular: Boolean, onBytes: (Long) -> Unit): Boolean = false

    /** Writes the map-online switch; `true` once stored. */
    suspend fun setMapOnline(on: Boolean): Boolean = false

    /** Writes *Find places by name online* (§19); `true` once stored. */
    suspend fun setSearchOnline(on: Boolean): Boolean = false

    /** Writes *Apple Maps* for the places map (§21); `true` once stored. */
    suspend fun setAppleMaps(on: Boolean): Boolean = false
}

/**
 * [SetupSheetSource] over the client. ⚠ Every read says *unknown* rather than guess: a failed consent
 * read is not "off", and a failed catalog read is not "nothing to offer".
 */
class ClientSetupSheetSource(
    private val client: TenshuClient,
    private val backup: BackupPreferences? = null,
    private val media: MediaSourceProvider? = null,
    private val identity: DeviceIdentity = DeviceIdentity(client),
    /** Features this device cannot run ([SetupSheet.Inputs.notHere]). */
    private val notHere: Set<InferenceCapability> = emptySet(),
    /** The *Places* page's regions; `null` where Photos draws no places map, and then there is no page. */
    private val places: PlacesSetupSource? = null,
    private val mapOnline: PlacesMapOnlineSettings? = null,
    /** *Find places by name online* (§19): the Places page's third row. */
    private val searchOnline: PlaceSearchOnlineSettings? = null,
    /** *Apple Maps* for the places map (§21): bound on iOS and macOS only, and then the page draws its row. */
    private val appleMaps: PlacesAppleMapsSettings? = null,
    /**
     * This runtime's sync state, for whether the realm can be asked ([realmAnswers]). ⚠ iOS passes its own
     * in-process one: the stored row there is shared by every app of the group, and may be a sibling's.
     */
    private val connectivity: Flow<String?> = flow { emitAll(syncConnectivity(client)) },
) : SetupSheetSource {

    override fun realmOpened(): Flow<Unit> =
        connectivity.map { it != null && it != SyncHealthStatus.CONNECTIVITY_LOCKED }
            .distinctUntilChanged().filter { it }.map { }

    private suspend fun realmOpen(): Boolean = realmAnswers(
        ownerId = client.syncService.getSyncStatus().getOrNull()?.ownerId?.get(),
        connectivity = withTimeoutOrNull(HEALTH_WAIT_MS) { connectivity.first() },
    )

    override suspend fun device(): String? = identity.awaitOrNull()

    override fun forget() {
        places?.forget()
    }

    override suspend fun inputs(): SetupSheet.Inputs {
        val device = identity.awaitOrNull()
        // ⚠⚠ The sheet also opens over an empty library, and no realm or a locked one reads as empty too:
        // there the missing answer is unknown, never "not asked yet".
        val open = runCatchingCancellable { realmOpen() }.getOrDefault(false)
        val answered = device?.takeIf { open }?.let { client.preferenceService.readOnceForDeviceOrNull(PhotosPreferences.FeatureOfferAnswered, it) }
        val backupState = backup?.let { prefs ->
            runCatchingCancellable { SetupSheet.Backup(prefs.readEnabledOrNull() ?: return@runCatchingCancellable null, prefs.readVideos()) }
                .getOrNull()
        }
        return SetupSheet.Inputs(
            answered = answered,
            catalog = catalog(),
            installedModelIds = installed(),
            consents = device?.let { consents(it) },
            backup = backupState,
            backupUnknown = backup != null && backupState == null,
            notHere = notHere,
            // ⚠ Only while the question is open: the regions cost a library read, and Settings does not
            // draw the page.
            places = if (answered == false) placesPage() else null,
        )
    }

    private suspend fun placesPage(): SetupSheet.Places? {
        val source = places ?: return null
        // A page with no map row of either kind would ask nothing about the map.
        if (mapOnline == null && appleMaps == null) return null
        val regions = runCatchingCancellable { source.regions() }.getOrDefault(PlacesRegions(emptyList(), ready = false))
        return SetupSheet.Places(
            toDownload = regions.toDownload,
            mapsReady = regions.ready,
            mapOnline = mapOnline?.let { runCatchingCancellable { it.readOrNull() }.getOrNull() },
            // ⚠ Unbound or unread is unknown, and an unknown switch is no page (`SetupSheet.sheet`).
            searchOnline = searchOnline?.let { runCatchingCancellable { it.readOrNull() }.getOrNull() },
            mapOnlineHere = mapOnline != null,
            appleMaps = appleMaps?.let { runCatchingCancellable { it.readOrNull() }.getOrNull() },
            appleMapsHere = appleMaps != null,
        )
    }

    override suspend fun downloadMaps(
        regions: List<SetupSheet.MapRegion>,
        allowsCellular: Boolean,
        onBytes: (Long) -> Unit,
    ): Boolean {
        val source = places ?: return false
        var done = 0L
        var all = true
        for (region in regions) {
            val landed = runCatchingCancellable { source.download(region.regionId, allowsCellular) { onBytes(done + it) } }.getOrDefault(false)
            if (landed) done += region.byteSize else all = false
            onBytes(done)
        }
        return all
    }

    override suspend fun setMapOnline(on: Boolean): Boolean = mapOnline?.set(on) ?: false

    override suspend fun setSearchOnline(on: Boolean): Boolean = searchOnline?.set(on) ?: false

    override suspend fun setAppleMaps(on: Boolean): Boolean = appleMaps?.set(on) ?: false

    private suspend fun catalog(): List<SetupSheet.CatalogEntry>? = runCatchingCancellable {
        val result = client.inferenceService.availableModels()
        if (result is TResult.Success) {
            result.value?.toList()?.map { SetupSheet.CatalogEntry(it.modelId.get(), it.capabilityIds(), it.byteSize.get()) }
        } else {
            null
        }
    }.getOrNull()

    private suspend fun installed(): Set<String>? = runCatchingCancellable {
        val result = client.inferenceService.installedModels()
        if (result is TResult.Success) result.value?.toList()?.map { it.modelId.get() }?.toSet() else null
    }.getOrNull()

    private suspend fun consents(device: String): Map<InferenceCapability, SetupSheet.Consent>? {
        val wanted = SetupSheet.Feature.entries.flatMap { it.capabilities }.distinct()
        return wanted.associateWith { capability ->
            val realm = client.preferenceService.readOnceOrNull(capability.realmConsent) ?: return null
            val here = client.preferenceService.readOnceForDeviceOrNull(capability.deviceConsent, device) ?: return null
            SetupSheet.Consent(realm, here)
        }
    }

    override suspend fun markAnswered(): Boolean {
        val device = identity.awaitOrNull() ?: return false
        return stored { client.preferenceService.setForDevice(PhotosPreferences.FeatureOfferAnswered, true, device) }
    }

    override suspend fun setUp(capabilities: List<InferenceCapability>, allowsCellular: Boolean): SetUpOutcome {
        val result = runCatchingCancellable { client.inferenceService.setUpFeatures(capabilities, allowsCellular) }.getOrNull()
        val rows = (result as? TResult.Success)?.value?.toList() ?: return SetUpOutcome.NotServed
        return SetUpOutcome.Started(rows.mapNotNull { it.toProgress() })
    }

    override suspend fun backUp(videos: Boolean): Boolean {
        val prefs = backup ?: return true
        return runCatchingCancellable {
            if (videos) prefs.setVideos(true)
            prefs.setEnabled(true)
            // As Drive's switch (`drive-synced-folders-phase2.md` §3.7): a gallery with nothing chosen
            // backs up every folder.
            val source = media
            if (source != null && source.selectsAllBucketsByDefault && prefs.readSelectedBuckets().isEmpty()) {
                val all = source.listBuckets(includeVideo = videos).map { it.id }
                if (all.isNotEmpty()) prefs.setSelectedBuckets(all)
            }
            // ⚠ Read back: these writes do not say whether they were stored.
            prefs.readEnabledOrNull() == true && (!videos || prefs.readVideos())
        }.getOrDefault(false)
    }

    override suspend fun progress(): List<SetupProgress>? = runCatchingCancellable {
        val result = client.inferenceService.featureSetups()
        (result as? TResult.Success)?.value?.toList()?.mapNotNull { it.toProgress() }
    }.getOrNull()

    override suspend fun setIndexingPaused(paused: Boolean) {
        val device = identity.awaitOrNull() ?: return
        runCatchingCancellable { client.preferenceService.setForDevice(IndexingPaused, paused, device) }
    }

    private fun FeatureSetupState.toProgress(): SetupProgress? {
        val capability = InferenceCapability.entries.firstOrNull { it.id == capabilityId.get() } ?: return null
        return SetupProgress(
            capability = capability,
            phase = phase.get(),
            reason = reason.get(),
            downloadedBytes = downloadedBytes.get(),
            totalBytes = totalBytes.get(),
            indexedFiles = indexedFiles.get(),
            totalFiles = totalFiles.get(),
        )
    }
}

/**
 * Whether the realm can say if the sheet was answered: this device has one ([ownerId]) and it is not
 * locked. An unknown [connectivity] does not hold the sheet back.
 */
internal fun realmAnswers(ownerId: String?, connectivity: String?): Boolean =
    !ownerId.isNullOrBlank() && connectivity != SyncHealthStatus.CONNECTIVITY_LOCKED

/** How long Control's health row is waited for before the realm counts as open. */
private const val HEALTH_WAIT_MS = 2_000L

/**
 * The sheet, Settings → On-device recognition and the strip for this app run, held outside any screen (as ST-3's
 * offer was): an answer written from a screen's scope is lost when the user taps away at once.
 *
 * ⚠ The sheet is decided once per run and pairing, and never comes back once answered. [refresh] reads
 * again while the question is open, so a model the user installed in Control meanwhile changes what it
 * offers. ⚠⚠ Control can be paired anew while this run goes on, and that device has answered nothing:
 * [refresh] drops everything held here when the device's id has moved.
 */
class SetupSheetState(
    private val source: SetupSheetSource,
    private val scope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, _ -> }),
    private val pollEvery: Duration = POLL_EVERY,
) {
    private val _sheet = MutableStateFlow<SetupSheet.Sheet?>(null)
    private val _rows = MutableStateFlow<List<SetupSheet.Row>?>(null)
    private val _strip = MutableStateFlow<List<SetupProgress>>(emptyList())
    private val _fallback = MutableStateFlow<List<SetupSheet.Feature>>(emptyList())
    private val _paused = MutableStateFlow(false)
    private val _maps = MutableStateFlow<MapsDownload?>(null)
    private val reading = Mutex()

    /** The device everything held here is about; `null` until known. */
    private var device: String? = null

    /** Counts the pairings of this run: work begun under an earlier one leaves its result unwritten. */
    @Volatile
    private var pairing = 0

    /** The running *Download maps*, for [forget] to stop following. */
    @Volatile
    private var mapsJob: Job? = null

    @Volatile
    private var answered = false

    @Volatile
    private var answerSaved = true

    /** The features of a *Continue* not yet handed to the proxy: [saveAnswer] waits for them. */
    @Volatile
    private var asking = false

    /** One writer of an answer at a time: [accept]'s own, or the retry of a later [refresh]. */
    private val saving = Mutex()

    @Volatile
    private var allowsCellular = false

    /** A map-online yes not yet stored: tried again at the next read, and the answer waits for it. */
    @Volatile
    private var mapOnlinePending = false

    /** A *Find places by name online* yes not yet stored: [mapOnlinePending]'s rule. */
    @Volatile
    private var searchOnlinePending = false

    /** An *Apple Maps* yes not yet stored: [mapOnlinePending]'s rule. */
    @Volatile
    private var appleMapsPending = false

    /** A backup yes not yet stored, and whether with videos: [mapOnlinePending]'s rule. */
    @Volatile
    private var backUpPending: Boolean? = null

    /** Regions *Download maps* asked for that have not landed, and their mobile-data choice. */
    @Volatile
    private var mapsPending: Pair<List<SetupSheet.MapRegion>, Boolean>? = null

    private val mapsRunning = Mutex()

    /** Lines the user took off the strip; a new setup of the same feature brings them back. */
    private val dismissed = MutableStateFlow<Set<InferenceCapability>>(emptySet())

    /** One poll loop for the run: each kick restarts it with an immediate read. */
    private val kicks = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    init {
        scope.launch { kicks.collectLatest { pollUntilSettled() } }
        // Unlocked in Control while Photos was already back in front: nothing else would read again.
        // ⚠ After a read under way, which may have asked the realm while it was still locked.
        scope.launch {
            source.realmOpened().catch { e -> if (e is CancellationException) throw e }
                .collect { reading.withLock { }; refresh() }
        }
    }

    /** The sheet to show, or `null`. */
    val sheet: StateFlow<SetupSheet.Sheet?> = _sheet.asStateFlow()

    /** Settings → On-device recognition: the same rows, whatever was answered; `null` while unknown. */
    val rows: StateFlow<List<SetupSheet.Row>?> = _rows.asStateFlow()

    /** The strip above the feed: setups under way, paused or failed. */
    val strip: StateFlow<List<SetupProgress>> = _strip.asStateFlow()

    /** Features an older Control could not set up: the strip offers each one's page instead. */
    val fallback: StateFlow<List<SetupSheet.Feature>> = _fallback.asStateFlow()

    /** The strip's map line while *Download maps* runs, or once it failed; `null` otherwise. */
    val maps: StateFlow<MapsDownload?> = _maps.asStateFlow()

    /** Whether the user paused indexing from the strip, as this run knows it. */
    val paused: StateFlow<Boolean> = _paused.asStateFlow()

    /** Reads again. ⚠ One read at a time; a trigger during one is dropped, the next one reads. */
    fun refresh() {
        if (!reading.tryLock()) return
        scope.launch {
            try {
                // ⚠ Before the retries below: a yes given to the old pairing is no answer for the new one.
                source.device()?.let { now ->
                    if (device != null && device != now) forget()
                    device = now
                }
                if (!answerSaved && saving.tryLock()) {
                    try {
                        storeSwitches()
                        saveAnswer()
                    } finally {
                        saving.unlock()
                    }
                }
                val inputs = source.inputs()
                _rows.value = SetupSheet.rows(inputs) ?: _rows.value
                // ⚠ Only ever shows the first sheet or takes one away: an unknown read never hides a
                // sheet that is up, and an answered one never comes back.
                val next = SetupSheet.sheet(inputs)
                if (next != null || inputs.answered == true) {
                    _sheet.update { up ->
                        when {
                            answered -> null
                            // ⚠ A Places page that could not be read again is unknown, not gone: the
                            // user may be on it with rows ticked.
                            // ⚠ Also when the page was read but one of its switches was not (`known` false): a
                            // transient failed read must not take the page from under the user, which on a
                            // phone with no feature rows leaves a Continue that only skips.
                            up?.places != null && next?.places == null -> next?.copy(places = up.places)
                            else -> next
                        }
                    }
                }
            } finally {
                reading.unlock()
            }
            followProgress()
            // Maps refused on mobile data wait for Wi-Fi by trying again whenever Photos comes back.
            retryMaps()
        }
    }

    private fun forget() {
        source.forget()
        pairing++
        // ⚠ Else the old pairing's download holds [mapsRunning], and the new one's yes is dropped.
        mapsJob?.cancel()
        asking = false
        answered = false
        answerSaved = true
        mapOnlinePending = false
        searchOnlinePending = false
        appleMapsPending = false
        backUpPending = null
        mapsPending = null
        allowsCellular = false
        dismissed.value = emptySet()
        _sheet.value = null
        _rows.value = null
        _strip.value = emptyList()
        _fallback.value = emptyList()
        _paused.value = false
        _maps.value = null
    }

    /** *Skip*, or Continue with nothing on (§4). */
    fun skip() {
        answer()
        scope.launch { saving.withLock { saveAnswer() } }
    }

    private suspend fun storeSwitches() {
        val mine = pairing
        // ⚠ A write that ends after a new pairing says nothing about that one's answer.
        suspend fun store(write: suspend () -> Boolean, stored: (Boolean) -> Unit) {
            val landed = write()
            if (mine == pairing) stored(landed)
        }
        if (mapOnlinePending) store({ source.setMapOnline(true) }) { mapOnlinePending = !it }
        if (searchOnlinePending) store({ source.setSearchOnline(true) }) { searchOnlinePending = !it }
        if (appleMapsPending) store({ source.setAppleMaps(true) }) { appleMapsPending = !it }
        backUpPending?.let { videos -> store({ source.backUp(videos) }) { if (it) backUpPending = null } }
    }

    /**
     * Stores *answered*, ⚠⚠ **last**: only once every switch and backup of the answer are stored and the
     * proxy was asked for the features (those it did not take keep their *Finish setting this up* line for
     * this run). The pending yeses live in this process alone, so an answer stored before them and a
     * process that ends in between would lose a yes for good, the sheet never asking again. Stored last,
     * the same end brings the sheet back, with the switches already stored shown on.
     */
    private suspend fun saveAnswer() {
        if (asking || mapOnlinePending || searchOnlinePending || appleMapsPending || backUpPending != null) return
        if (answerSaved) return
        val mine = pairing
        val saved = source.markAnswered()
        if (mine == pairing) answerSaved = saved
    }

    /** *Continue*: the user's yes, done by the proxy (OB-D1). */
    fun accept(choice: SetupSheet.Choice) {
        // ⚠ A second tap before the sheet has gone: it has no sheet to read, and would clear the first's yeses.
        if (answered) return
        val rows = _sheet.value?.rows.orEmpty()
        val places = _sheet.value?.places
        if (choice.isEmpty) return skip()
        val mine = pairing
        asking = true
        mapOnlinePending = choice.mapOnline && places?.mapOnline == false
        searchOnlinePending = choice.searchOnline && places?.searchOnline == false
        appleMapsPending = choice.appleMaps && places?.appleMaps == false
        backUpPending = choice.videos.takeIf { choice.backUp }
        answer()
        allowsCellular = choice.allowsCellular
        val regions = places?.toDownload.orEmpty()
        if (choice.downloadMaps && regions.isNotEmpty()) scope.launch { downloadMaps(regions, choice.allowsCellular) }
        scope.launch {
            saving.withLock {
                coroutineScope {
                    launch { storeSwitches() }
                    launch {
                        val capabilities = SetupSheet.capabilitiesFor(rows, choice.features)
                        if (capabilities.isNotEmpty()) {
                            start(capabilities, choice.features.filter { feature -> rows.any { it.feature == feature } })
                        }
                        if (mine == pairing) asking = false
                    }
                }
                saveAnswer()
            }
        }
    }

    /**
     * Asks the proxy to set [capabilities] up. ⚠ A refusal is not silence: the user pressed Continue,
     * so a feature the proxy refused gets the same *Finish setting this up in Control* line as one an
     * older Control could not serve.
     */
    private suspend fun start(capabilities: List<InferenceCapability>, features: List<SetupSheet.Feature>) {
        dismissed.update { it - capabilities.toSet() }
        val mine = pairing
        val outcome = source.setUp(capabilities, allowsCellular)
        if (mine != pairing) return
        when (outcome) {
            is SetUpOutcome.Started -> {
                // ⚠ A feature falls back only when nothing asked for it was taken: *By the words* whose
                // documents half is refused still reads text in photos, and that is not a failure.
                val refusedCaps = outcome.rows.filter { it.phase == FeatureSetupState.Phases.REFUSED }.map { it.capability }.toSet()
                val takenCaps = outcome.rows.filter { it.phase != FeatureSetupState.Phases.REFUSED }.map { it.capability }.toSet()
                val refused = SetupSheet.Feature.entries.filter { feature ->
                    feature.capabilities.any { it in refusedCaps } && feature.capabilities.none { it in takenCaps }
                }
                if (refused.isNotEmpty()) _fallback.update { (it + refused).distinct() }
                _strip.value = outcome.rows.filter { it.phase != FeatureSetupState.Phases.REFUSED }
                followProgress()
            }
            SetUpOutcome.NotServed -> _fallback.update { (it + features).distinct() }
        }
    }

    /**
     * *Download maps*: the regions one after another through Control, the strip's map line following
     * them. ⚠ Control refuses a region on mobile data unless the user allowed it, so a failure is kept and
     * tried again at each read (Photos coming back): that is how the maps wait for Wi-Fi. The line stays
     * until they land or the user dismisses it, which also stops the retries.
     */
    private suspend fun downloadMaps(regions: List<SetupSheet.MapRegion>, allowsCellular: Boolean) {
        if (!mapsRunning.tryLock()) return
        val mine = pairing
        try {
            mapsJob = currentCoroutineContext()[Job]
            mapsPending = regions to allowsCellular
            val total = regions.sumOf { it.byteSize }
            _maps.value = MapsDownload(0L, total)
            val landed = source.downloadMaps(regions, allowsCellular) { bytes ->
                if (mine == pairing) _maps.value = MapsDownload(bytes.coerceAtMost(total), total)
            }
            if (mine != pairing) return
            if (landed) mapsPending = null
            _maps.value = if (landed) null else _maps.value?.copy(failed = true) ?: MapsDownload(0L, total, failed = true)
        } finally {
            mapsRunning.unlock()
        }
    }

    /** *Retry* on a failed map line. */
    fun retryMaps() {
        val pending = mapsPending ?: return
        scope.launch { downloadMaps(pending.first, pending.second) }
    }

    /** Takes a failed map line off the strip, and stops trying again. */
    fun dismissMaps() {
        mapsPending = null
        _maps.update { it?.takeUnless { line -> line.failed } }
    }

    /** The strip's Pause and Resume: IN-D6's visible switch. */
    fun setPaused(paused: Boolean) {
        _paused.value = paused
        scope.launch {
            source.setIndexingPaused(paused)
            // ⚠ A first pass that found indexing paused has ended as PAUSED in the proxy, and nothing
            // restarts it when the switch flips back: Resume asks for it again.
            val ended = _strip.value.filter { it.phase == FeatureSetupState.Phases.PAUSED }.map { it.capability }
            if (!paused && ended.isNotEmpty()) start(ended, emptyList()) else followProgress()
        }
    }

    /** Takes a finished or failed line off the strip, or a fallback line once its page was opened. */
    fun dismiss(capability: InferenceCapability) {
        dismissed.update { it + capability }
        _strip.update { lines -> lines.filterNot { it.capability == capability && !it.underWay } }
        _fallback.update { features -> features.filterNot { capability in it.capabilities } }
    }

    private fun answer() {
        answered = true
        answerSaved = false
        _sheet.value = null
    }

    /**
     * Reads the proxy's setups, and again every [pollEvery] while one is under way. ⚠ [now] restarts a
     * poll that is waiting, so a Continue or a Pause shows at once rather than after the wait.
     */
    private fun followProgress() {
        kicks.tryEmit(Unit)
    }

    private suspend fun pollUntilSettled() {
        while (true) {
            val lines = source.progress()
            if (lines == null) {
                // ⚠ Control may be restarting: a line still drawn would stand on its last numbers.
                if (_strip.value.none { it.underWay }) return
                delay(pollEvery)
                continue
            }
            val hidden = dismissed.value
            // ⚠ A line that is done leaves the strip (§4: it goes when the work is done); a failed one
            // stays until dismissed, and a dismissed one stays gone.
            _strip.value = lines.filter {
                it.phase != FeatureSetupState.Phases.DONE && it.phase != FeatureSetupState.Phases.REFUSED && it.capability !in hidden
            }
            if (lines.none { it.underWay }) return
            delay(pollEvery)
        }
    }

    companion object {
        /** How often the strip asks while a setup is under way. */
        val POLL_EVERY: Duration = 2.seconds
    }
}
