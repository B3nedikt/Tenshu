package app.tenshu.photos.ui.setup

import app.tenshu.ingest.DeviceIdentity
import app.tenshu.photos.settings.PhotosPreferences
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.common.app.SettingsTopic
import org.tenshu.core.common.util.runCatchingCancellable
import org.tenshu.core.TResult
import org.tenshu.inference.InferenceCapability
import org.tenshu.inference.availableModels
import org.tenshu.inference.installedModels
import org.tenshu.inference.capabilityIds
import org.tenshu.inference.client.inferenceService
import org.tenshu.preference.client.preferenceService
import org.tenshu.preference.client.readOnceForDeviceOrNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Duration
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineExceptionHandler
import org.tenshu.core.common.app.OpenTargetResult
import kotlin.concurrent.Volatile
import kotlinx.coroutines.sync.Mutex
import org.tenshu.preference.client.setForDevice

/**
 * The first-run offer of a model feature in Photos (`control-settings-topics.md` §7, ST-3).
 *
 * ⚠⚠ **What it may offer is the capability's own property.** Only [InferenceCapability.offerable]
 * members, and only those Photos has copy for ([COPY]). Face clustering is `offerableInOnboarding =
 * false` and has no copy, so it can never appear, whatever happens to either list. Pets join the day
 * `PET_RECOGNITION` is flipped to offerable, which §7 ties to PT-5a and the cross-day re-measurement.
 *
 * ⚠⚠ **Neutral, and it states the cost first** (§7): the title is the feature's own name, the body
 * gives the download size and when indexing runs, and *Not now* is as easy as *Set up*. Nothing is
 * downloaded or switched on here; the button only opens the feature page (ST-D4).
 *
 * ⚠ **No size, no offer.** The size comes from the proxy's catalog. A card that could not say what
 * the download costs would be asking for a decision without its price.
 */
object FeatureOffer {

    /** What Photos would offer, in order, if offerable. */
    private val CANDIDATES: List<InferenceCapability> =
        listOf(InferenceCapability.SEMANTIC_IMAGE_SEARCH, InferenceCapability.PET_RECOGNITION)

    /** Photos' words for each feature it may offer. ⚠ No entry for faces, by design. */
    internal val COPY: Map<InferenceCapability, String> = mapOf(
        InferenceCapability.SEMANTIC_IMAGE_SEARCH to "Search photos by description",
        InferenceCapability.PET_RECOGNITION to "Group your photos by the cats and dogs in them",
    )

    const val SET_UP: String = "Set up in Control"
    const val NOT_NOW: String = "Not now"

    /** One model in the catalog, as far as this offer cares. */
    data class CatalogEntry(val modelId: String, val capabilityIds: List<String>, val byteSize: Long)

    /**
     * Everything the decision reads. `null` means unknown: no device identity yet, a failed read, or
     * a list the proxy did not answer.
     */
    data class Inputs(
        val answered: Boolean?,
        val catalog: List<CatalogEntry>?,
        val installedModelIds: Set<String>?,
    )

    /**
     * ⚠ [title] and [body] are the English words; a Compose shell draws [capability], [megabytes] and
     * [upTo] through its own string resources instead, so the offer follows the device's language.
     */
    data class Card(
        val capability: InferenceCapability,
        val title: String,
        val body: String,
        val topic: SettingsTopic,
        val megabytes: Long,
        val upTo: Boolean,
    )

    /**
     * The card to show, or `null`. ⚠ Unknown is no: a catalog or install list that did not answer
     * shows nothing, because the card would otherwise offer a download the device may already have.
     */
    fun card(inputs: Inputs): Card? {
        if (inputs.answered != false) return null
        val catalog = inputs.catalog ?: return null
        val installed = inputs.installedModelIds ?: return null
        val capability = CANDIDATES
            .filter { it in InferenceCapability.offerable && it in COPY }
            .firstOrNull { capability ->
                val serving = catalog.filter { capability.id in it.capabilityIds }
                // ⚠ Offered only when a model for it exists and none is installed here: the card asks
                // for a download, and a device that has the model needs only the switch.
                serving.isNotEmpty() && serving.none { it.modelId in installed }
            }
            ?: return null
        // ⚠ The largest model that serves it, said as "up to" when they differ: the feature page may
        // install any of them, and an understated price is the one that ends in a complaint.
        val sizes = catalog.filter { capability.id in it.capabilityIds }.map { it.byteSize }
        if (sizes.any { it <= 0 }) return null
        val bytes = sizes.max()
        val size = if (sizes.distinct().size > 1) "up to ${megabytes(bytes)} MB" else "about ${megabytes(bytes)} MB"
        return Card(
            capability = capability,
            title = COPY.getValue(capability),
            body = "A download of $size. Looking through your photos uses battery, so it runs on this " +
                "device while it's idle and charging.",
            topic = SettingsTopic.ModelCapability(capability.id),
            megabytes = megabytes(bytes),
            upTo = sizes.distinct().size > 1,
        )
    }

    /**
     * Whether the offer was answered on this device: `null` when that cannot be told — no device
     * identity yet, or a read that failed. ⚠⚠ A failed read is never "not answered": the plain read
     * answers a failure with the default (`false`), which brought a dismissed card back whenever
     * Control was slow.
     */
    fun answeredFrom(deviceKnown: Boolean, read: Boolean?): Boolean? = if (!deviceKnown) null else read

    /** Whether [inputs] settle the question for this run, so it need not be read again. */
    internal fun settles(inputs: Inputs): Boolean =
        inputs.answered == true || (inputs.answered == false && inputs.catalog != null && inputs.installedModelIds != null)

    /** Whole megabytes, at least 1, the way a person reads a download size. */
    internal fun megabytes(bytes: Long): Long = maxOf(1L, (bytes + 500_000L) / 1_000_000L)
}

/** Reads [FeatureOffer.Inputs] and records the answer. */
interface FeatureOfferSource {
    suspend fun inputs(): FeatureOffer.Inputs

    /** The models installed on this device, or `null` when unknown. ⚠ Local; no catalog read. */
    suspend fun installedModelIds(): Set<String>?

    /** Ends the offer on this device, whichever button was pressed. */
    suspend fun markAnswered()
}

/** [FeatureOfferSource] over the client: the device preference and the proxy's model lists. */
class ClientFeatureOfferSource(
    private val client: TenshuClient,
    private val identity: DeviceIdentity = DeviceIdentity(client),
) : FeatureOfferSource {
    override suspend fun inputs(): FeatureOffer.Inputs {
        val device = identity.awaitOrNull()
        val answered = FeatureOffer.answeredFrom(
            deviceKnown = device != null,
            read = device?.let { client.preferenceService.readOnceForDeviceOrNull(PhotosPreferences.FeatureOfferAnswered, it) },
        )
        if (answered != false) return FeatureOffer.Inputs(answered = answered, catalog = null, installedModelIds = null)
        val catalog = runCatchingCancellable {
            val result = client.inferenceService.availableModels()
            if (result is TResult.Success) {
                result.value?.toList()?.map { FeatureOffer.CatalogEntry(it.modelId.get(), it.capabilityIds(), it.byteSize.get()) }
            } else {
                null
            }
        }.getOrNull()
        return FeatureOffer.Inputs(answered = false, catalog = catalog, installedModelIds = installedModelIds())
    }

    override suspend fun installedModelIds(): Set<String>? = runCatchingCancellable {
        val result = client.inferenceService.installedModels()
        if (result is TResult.Success) result.value?.toList()?.map { it.modelId.get() }?.toSet() else null
    }.getOrNull()

    override suspend fun markAnswered() {
        val device = identity.awaitOrNull() ?: return
        // ⚠ A failed write only means the offer can come back on a later launch; the card is already
        // gone for this one ([FeatureOfferState.answer]).
        runCatchingCancellable { client.preferenceService.setForDevice(PhotosPreferences.FeatureOfferAnswered, true, device) }
    }
}

/**
 * The offer for this app run, held outside any screen (ST-3).
 *
 * ⚠⚠ Process-wide on purpose. Held by the feed screen, it re-queried the catalog and popped in above
 * the grid every time the user came back from a photo; and an answer written from the screen's scope
 * was cancelled when the user tapped away at once, so the offer came back next launch.
 *
 * ⚠ [refresh] is called whenever the feed shows. It reads again only while the question is open: when
 * a read came back unknown (a slow Control at start), or while a card is showing, so a model the user
 * installed meanwhile takes the card away. It never brings an answered offer back.
 */
class FeatureOfferState(
    private val source: FeatureOfferSource,
    // ⚠ A handler, so a throw from a read or an open ends that attempt rather than the app.
    private val scope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, _ -> }),
    /** How long to wait before asking again after an unknown answer (a slow Control at start). */
    private val retryAfter: Duration = RETRY_AFTER,
    /** How many such retries a run makes before waiting for the next trigger instead. */
    private val maxRetries: Int = 8,
) {
    private val _card = MutableStateFlow<FeatureOffer.Card?>(null)
    private val _failure = MutableStateFlow<ModelSetup.OpenFailure?>(null)
    private val reading = Mutex()
    private val opening = Mutex()

    @Volatile
    private var settled = false

    @Volatile
    private var answered = false

    /** A [refresh] arrived while a read was in flight; run one more when it ends. */
    @Volatile
    private var again = false

    @Volatile
    private var retries = 0

    /** What the showing card was decided from, so a re-check needs only the install list. */
    @Volatile
    private var shownFrom: FeatureOffer.Inputs? = null

    /** The card to show, or `null`. */
    val card: StateFlow<FeatureOffer.Card?> = _card.asStateFlow()

    /** Why the last *Set up* did not open, or `null`. */
    val failure: StateFlow<ModelSetup.OpenFailure?> = _failure.asStateFlow()

    /** Reads the offer if the question is still open (see the class note). ⚠ At most one read at a time. */
    fun refresh() {
        if (answered || (settled && _card.value == null)) return
        _failure.value = null
        // ⚠⚠ Queue first, then try the lock: a trigger during a read is queued, not dropped (Codex),
        // and setting the flag BEFORE `tryLock` closes the window in which the read in flight released
        // the lock and checked the flag between this caller's failed `tryLock` and its write.
        again = true
        if (!reading.tryLock()) return
        again = false
        scope.launch {
            try {
                val previous = shownFrom
                val inputs = if (_card.value != null && previous != null) {
                    // ⚠ A card is up: only whether its model got installed meanwhile can change it.
                    previous.copy(installedModelIds = source.installedModelIds() ?: return@launch)
                } else {
                    source.inputs()
                }
                if (answered) return@launch
                val next = FeatureOffer.card(inputs)
                shownFrom = if (next != null) inputs else null
                if (FeatureOffer.settles(inputs)) settled = true
                // ⚠ A re-read may only take a showing card away, or show the first one; an unknown answer
                // never hides a card that is up.
                // ⚠⚠ Published with `update`, which re-runs if the value changed under it, and re-reads
                // [answered] each time: a *Not now* landing between the check above and this write
                // otherwise had its cleared card put back for the rest of the run (Codex). [answer]
                // sets the flag before it clears, so either this sees the flag or its write is replaced.
                if (next != null || FeatureOffer.settles(inputs)) _card.update { if (answered) null else next }
                // ⚠ Unknown with the feed just sitting there: no trigger would fire, so ask again later,
                // a bounded number of times.
                if (!FeatureOffer.settles(inputs) && next == null && retries < maxRetries) {
                    retries++
                    scope.launch {
                        delay(retryAfter)
                        refresh()
                    }
                }
            } finally {
                reading.unlock()
                if (again) {
                    again = false
                    refresh()
                }
            }
        }
    }

    /** Ends the offer: gone now, and written for later launches outside any screen's scope. */
    fun answer() {
        answered = true
        _card.value = null
        _failure.value = null
        scope.launch { source.markAnswered() }
    }

    /**
     * *Set up*: opens the page and, if it opened, ends the offer. ⚠ In this holder's scope, so leaving
     * the screen mid-open cannot lose the answer, and a second tap while one is open does nothing.
     */
    fun setUp(open: suspend () -> OpenTargetResult) {
        if (!opening.tryLock()) return
        _failure.value = null
        scope.launch {
            try {
                val problem = ModelSetup.failureKind(open())
                if (problem == null) answer() else _failure.value = problem
            } finally {
                opening.unlock()
            }
        }
    }

    companion object {
        /** How long a run waits before asking again after an unknown answer. */
        val RETRY_AFTER: Duration = 15.seconds
    }
}
